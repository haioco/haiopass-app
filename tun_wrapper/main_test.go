package main

import "testing"

func check(t *testing.T, args []string, wantSocket, wantPath string) {
	t.Helper()
	socket, path, rest, ok := parseArgs(args)
	if !ok {
		t.Fatalf("parseArgs(%v): not ok", args)
	}
	if socket != wantSocket || path != wantPath {
		t.Errorf("parseArgs(%v) = (%q, %q), want (%q, %q)", args, socket, path, wantSocket, wantPath)
	}
	if len(rest) == 0 || rest[0] != wantPath {
		t.Errorf("parseArgs(%v): rest = %v, want first element %q", args, rest, wantPath)
	}
}

func TestParseArgsLinkerKept(t *testing.T) {
	// linker64 kept itself in argv[0]: [linker64, wrapper, socket, path, ...]
	check(t, []string{"/system/bin/linker64", "/data/x/tun_wrapper", "haio_tun_fd_socket", "/data/x/tun2socks", "--device", "fd://3"},
		"haio_tun_fd_socket", "/data/x/tun2socks")
}

func TestParseArgsLinkerDropped(t *testing.T) {
	// linker64 dropped itself: [wrapper, socket, path, ...]
	check(t, []string{"/data/x/tun_wrapper", "haio_tun_fd_socket", "/data/x/tun2socks", "--device", "fd://3"},
		"haio_tun_fd_socket", "/data/x/tun2socks")
}

func TestParseArgsTooShort(t *testing.T) {
	for _, args := range [][]string{
		nil,
		{"/data/x/tun_wrapper"},
		{"/data/x/tun_wrapper", "haio_tun_fd_socket"},
		{"/system/bin/linker64", "/data/x/tun_wrapper", "haio_tun_fd_socket"},
	} {
		if _, _, _, ok := parseArgs(args); ok {
			t.Errorf("parseArgs(%v) unexpectedly ok", args)
		}
	}
}
