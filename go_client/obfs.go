// SPDX-License-Identifier: MIT
// obfs.go — WebRTC SRTP-like obfuscation for DTLS traffic
// Each UDP packet is wrapped in an RTP header making it indistinguishable
// from a real WebRTC OPUS audio stream to DPI systems.
//
// Packet format:
//   [RTP Header 12 bytes][ChaCha20-Poly1305 payload+tag][Padding 0-N bytes][PadLen 1 byte]
//
// The RTP header fields (SSRC + SeqNum + Timestamp) form the 12-byte AEAD
// nonce, so no separate nonce prefix is needed. The 12-byte header is the
// AEAD's associated data.
//
// Unwrap still recognizes a 24-byte (base + RFC 8285 one-byte-header
// extension) variant on receive by checking the X bit — that longer format
// existed briefly and some deployed servers may still send it — but this
// client always WRITES the plain 12-byte form.

package main

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"strings"
	"sync"

	"golang.org/x/crypto/chacha20poly1305"
)

var aeadCache sync.Map // ключ: struct{cipher obfsCipher; key [wrapKeyLen]byte}

// obfsCipher — AEAD-алгоритм obfs-слоя; фрейминг одинаков, отличается шифр.
// ChaCha20 — исходный протокол (все порты, кроме 46000), AES-256-GCM — новый
// (аппаратный AES на сервере и на телефонах с ARMv8 crypto extensions).
type obfsCipher int

const (
	obfsChaCha20 obfsCipher = iota
	obfsAESGCM
)

// activeObfsCipher выбирается в main.go по порту пира (46000 = AES).
var activeObfsCipher = obfsChaCha20

func getAEAD(key []byte) (cipher.AEAD, error) {
	return getAEADFor(key, activeObfsCipher)
}

func getAEADFor(key []byte, c obfsCipher) (cipher.AEAD, error) {
	if len(key) != wrapKeyLen {
		return nil, fmt.Errorf("obfs: key must be %d bytes", wrapKeyLen)
	}
	// Ключ кэша — массив, а не string(key): string конвертация аллоцировала
	// на КАЖДЫЙ пакет горячего пути.
	var ck = struct {
		c obfsCipher
		k [wrapKeyLen]byte
	}{c, [wrapKeyLen]byte{}}
	copy(ck.k[:], key)
	if val, ok := aeadCache.Load(ck); ok {
		return val.(cipher.AEAD), nil
	}
	var aead cipher.AEAD
	var err error
	if c == obfsAESGCM {
		block, blockErr := aes.NewCipher(key)
		if blockErr != nil {
			return nil, blockErr
		}
		aead, err = cipher.NewGCM(block)
	} else {
		aead, err = chacha20poly1305.New(key)
	}
	if err != nil {
		return nil, err
	}
	aeadCache.Store(ck, aead)
	return aead, nil
}

// ─── Configuration ───

// ObfsConfig holds per-session obfuscation parameters.
type ObfsConfig struct {
	SSRC        uint32 // Synchronization Source — random per session
	PayloadType uint8  // RTP payload type (111 = OPUS dynamic)
	PaddingMax  int    // Max random padding bytes appended
	Unified     bool
}

// NewObfsConfig creates a config with random SSRC and sane defaults.
// mode: "audio" (OPUS-like, PT 111), "video" (H264-like, PT 96), or "unified".
func NewObfsConfig(mode string) (*ObfsConfig, error) {
	var buf [4]byte
	if _, err := rand.Read(buf[:]); err != nil {
		return nil, err
	}

	pt := uint8(obfsAudioPT)
	pad := 24
	normalized := normalizeObfsMode(mode)
	if normalized == "video" {
		pt = obfsVideoPT
		pad = 60
	}

	return &ObfsConfig{
		SSRC:        binary.BigEndian.Uint32(buf[:]),
		PayloadType: pt,
		PaddingMax:  pad,
		Unified:     normalized == "unified",
	}, nil
}

func normalizeObfsMode(mode string) string {
	switch strings.ToLower(strings.TrimSpace(mode)) {
	case "video":
		return "video"
	case "unified":
		return "unified"
	}
	return "audio"
}

// obfsFillNonce deterministically fills a 12-byte AEAD nonce from RTP fields
// into the caller's stack buffer.
//
//	[SSRC 4B][SeqNum 2B][0x00 0x00][Timestamp 4B]
func obfsFillNonce(nonce *[12]byte, ssrc uint32, seq uint16, ts uint32) {
	binary.BigEndian.PutUint32(nonce[0:4], ssrc)
	binary.BigEndian.PutUint16(nonce[4:6], seq)
	// nonce[6], nonce[7] = 0x00 — zero padding for unique nonce space
	binary.BigEndian.PutUint32(nonce[8:12], ts)
}

// ─── Wrap (encrypt + add RTP header) ───

// obfsWrapPacket wraps a plaintext payload into an RTP-like packet with authenticated encryption.
func obfsWrapPacket(key, payload []byte, cfg *ObfsConfig, state *ObfsState) ([]byte, error) {
	return obfsWrapPacketBuf(key, payload, cfg, state, nil)
}

// obfsWrapPacketBuf — вариант с переиспользуемым выходным буфером: горячий
// путь (обёртка каждого пакета) переиспользует dst из пула. dst=nil
// аллоцирует новый срез.
func obfsWrapPacketBuf(key, payload []byte, cfg *ObfsConfig, state *ObfsState, dst []byte) ([]byte, error) {
	if len(key) != wrapKeyLen {
		return nil, fmt.Errorf("obfs: key must be %d bytes (got %d)", wrapKeyLen, len(key))
	}
	if len(payload) == 0 {
		return nil, errors.New("obfs: empty payload")
	}

	f, err := state.next(cfg, len(payload))
	if err != nil {
		return nil, err
	}
	var nonce [12]byte
	obfsFillNonce(&nonce, f.ssrc, f.seq, f.ts)

	padTotal, err := obfsShape(cfg, &f, len(payload))
	if err != nil {
		return nil, fmt.Errorf("obfs: padding random: %w", err)
	}

	headerLen := rtpHeaderLenLegacy
	if f.ext {
		headerLen = rtpHeaderLenFull
	}

	// Allocate/reuse output: header + payload + AEAD tag + padTotal
	outLen := headerLen + len(payload) + chacha20poly1305.Overhead + padTotal
	out := dst
	if cap(out) < outLen {
		out = make([]byte, outLen)
	} else {
		out = out[:outLen]
	}

	putRTPHeader(out, f, padTotal > 0)

	aead, err := getAEAD(key)
	if err != nil {
		return nil, fmt.Errorf("obfs: cipher init: %w", err)
	}
	sealed := aead.Seal(out[headerLen:headerLen], nonce[:], payload, out[:headerLen])

	// Random padding bytes
	padStart := headerLen + len(sealed)
	if padTotal > 1 {
		if _, err := rand.Read(out[padStart : padStart+padTotal-1]); err != nil {
			return nil, fmt.Errorf("obfs: padding bytes: %w", err)
		}
	}

	// Last byte = total padding count (RFC 3550 §5.1)
	if padTotal > 0 {
		out[outLen-1] = byte(padTotal)
	}

	return out, nil
}

// ─── Unwrap (strip RTP header + decrypt) ───

// obfsUnwrapPacket strips the RTP header+extension, removes padding, and
// decrypts the payload. Returns number of plaintext bytes written to dst.
func obfsUnwrapPacket(key, wire, dst []byte) (int, error) {
	if len(key) != wrapKeyLen {
		return 0, fmt.Errorf("obfs: key must be %d bytes (got %d)", wrapKeyLen, len(key))
	}
	if len(wire) < rtpHeaderLenLegacy+1 { // minimum: bare 12-byte header + at least 1 byte
		return 0, errors.New("obfs: packet too short")
	}

	// Validate RTP version
	if (wire[0] >> 6) != 2 {
		return 0, errors.New("obfs: not RTP v2")
	}

	headerLen, err := rtpHeaderLength(wire)
	if err != nil {
		return 0, err
	}
	if len(wire) < headerLen+1 {
		return 0, errors.New("obfs: packet too short for declared extension")
	}

	// Extract RTP fields for nonce
	seq := binary.BigEndian.Uint16(wire[2:4])
	ts := binary.BigEndian.Uint32(wire[4:8])
	ssrc := binary.BigEndian.Uint32(wire[8:12])

	// Handle padding (P bit)
	payloadEnd := len(wire)
	if wire[0]&0x20 != 0 {
		padLen := int(wire[len(wire)-1])
		if padLen == 0 || padLen > payloadEnd-headerLen {
			return 0, fmt.Errorf("obfs: invalid padding length %d", padLen)
		}
		payloadEnd -= padLen
	}

	ciphertextLen := payloadEnd - headerLen
	if ciphertextLen <= chacha20poly1305.Overhead {
		return 0, errors.New("obfs: no payload after stripping header/padding")
	}
	if ciphertextLen-chacha20poly1305.Overhead > len(dst) {
		return 0, errors.New("obfs: dst buffer too small")
	}

	// Build nonce and decrypt (на стеке)
	var nonce [12]byte
	obfsFillNonce(&nonce, ssrc, seq, ts)
	aead, err := getAEAD(key)
	if err != nil {
		return 0, fmt.Errorf("obfs: cipher init: %w", err)
	}
	plain, err := aead.Open(dst[:0], nonce[:], wire[headerLen:payloadEnd], wire[:headerLen])
	if err != nil {
		return 0, fmt.Errorf("obfs: auth: %w", err)
	}

	return len(plain), nil
}

// ─── Detection ───

// obfsIsRTPPacket checks if a raw UDP packet looks like our obfuscated RTP.
// Used by the server and client to reject non-obfuscated packets.
func obfsIsRTPPacket(wire []byte) bool {
	if len(wire) < rtpHeaderLenLegacy+1 {
		return false
	}
	// RTP version must be 2
	if (wire[0] >> 6) != 2 {
		return false
	}
	// Our payload types: 111 (audio) or 96 (video)
	pt := wire[1] & 0x7F
	return pt == 111 || pt == 96
}
