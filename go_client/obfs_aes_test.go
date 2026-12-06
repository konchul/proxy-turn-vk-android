package main

import (
	"bytes"
	"testing"
)

func TestObfsAESGCMRoundtripAllModes(t *testing.T) {
	prev := activeObfsCipher
	activeObfsCipher = obfsAESGCM
	defer func() { activeObfsCipher = prev }()

	key := bytes.Repeat([]byte{0x42}, wrapKeyLen)
	payloads := [][]byte{
		[]byte("short-opus"),
		bytes.Repeat([]byte{0xAB}, 600),
		bytes.Repeat([]byte{0xCD}, 1220),
	}

	for _, mode := range []string{"audio", "video", "unified"} {
		cfg, err := NewObfsConfig(mode)
		if err != nil {
			t.Fatalf("NewObfsConfig(%s): %v", mode, err)
		}
		state, err := NewObfsState()
		if err != nil {
			t.Fatalf("NewObfsState: %v", err)
		}
		state.OfferExtension()
		if err := func() error { return nil }(); err != nil {
			t.Fatal(err)
		}
		// Cover legacy 12B, RFC 8285 24B extension, and unified dual-stream modes.
		for phase, setup := range []func(){
			func() {},
			func() { state.EnableExtension() },
			func() {
				if cfg.Unified {
					state.EnableDual(key, cfg.SSRC)
				}
			},
		} {
			setup()
			var buf []byte
			dst := make([]byte, 2048)
			var replay replayWindow
			for _, p := range payloads {
				wire, wrapErr := obfsWrapPacketBuf(key, p, cfg, state, buf)
				if wrapErr != nil {
					t.Fatalf("mode=%s phase=%d wrap: %v", mode, phase, wrapErr)
				}
				buf = wire
				if !obfsIsRTPPacket(wire) {
					t.Fatalf("mode=%s phase=%d not RTP packet", mode, phase)
				}
				n, unwrapErr := obfsUnwrapPacket(key, wire, dst)
				if unwrapErr != nil {
					t.Fatalf("mode=%s phase=%d unwrap: %v", mode, phase, unwrapErr)
				}
				if !bytes.Equal(dst[:n], p) {
					t.Fatalf("mode=%s phase=%d payload mismatch", mode, phase)
				}
				if !replay.accept(key, wire) {
					t.Fatalf("mode=%s phase=%d replay rejected fresh packet", mode, phase)
				}
				if replay.accept(key, wire) {
					t.Fatalf("mode=%s phase=%d replay accepted duplicate", mode, phase)
				}
			}
		}
	}
}
