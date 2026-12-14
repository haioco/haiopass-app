package main

import (
	"log"
	"os"
	"runtime"
	"strings"
	"syscall"

	"golang.org/x/sys/unix"
)

// getLinkerPath returns the dynamic linker that must be exec'd so the target
// binary gets its own process image. 64-bit Android uses linker64 (APEX on
// Android 10+, /system/bin on Android 9), 32-bit Android uses /system/bin/linker.
func getLinkerPath() string {
	if runtime.GOARCH == "arm64" || runtime.GOARCH == "amd64" {
		apex := "/apex/com.android.runtime/bin/linker64"
		system := "/system/bin/linker64"
		if _, err := os.Stat(apex); err == nil {
			return apex
		}
		return system
	}
	return "/system/bin/linker"
}

// parseArgs splits the wrapper's argv into (socket name, tun2socks path,
// tun2socks args). The app execs us as
//
//	linker64 <wrapper> <socket-name> <tun2socks-path> [args...]
//
// but whether the linker keeps itself in argv[0] varies by Android build:
// AOSP images drop it, so os.Args becomes [wrapper, socket, path, ...] and
// the socket name lands at argv[1]. The tun2socks path is always an absolute
// path while the socket name never is, which is how the shift is detected.
// (Pre-4.0.7 this read os.Args[2]/os.Args[3] unconditionally and dialled a
// socket named after the tun2socks path on affected builds — the tunnel
// died in about a second: ticket 00722866.)
func parseArgs(args []string) (string, string, []string, bool) {
	base := 1
	if len(args) > 2 && strings.HasPrefix(args[1], "/") {
		base = 2
	}
	if len(args) < base+2 {
		return "", "", nil, false
	}
	return args[base], args[base+1], args[base+1:], true
}

func main() {
	socketName, tun2socksPath, tun2socksArgs, ok := parseArgs(os.Args)
	if !ok {
		log.Fatalf("Usage: %s <socket-name> <tun2socks-path> [tun2socks-args...]\n", os.Args[0])
	}

	log.Printf("tun_wrapper: connecting to socket: %s", socketName)

	tunFd, err := receiveFdViaSocket(socketName)
	if err != nil {
		log.Fatalf("Failed to receive TUN fd: %v", err)
	}
	log.Printf("tun_wrapper: received tunFd=%d", tunFd)

	if err := unix.Dup2(tunFd, 3); err != nil {
		log.Fatalf("dup2(tunFd=%d, 3) failed: %v", tunFd, err)
	}
	log.Printf("tun_wrapper: dup2 done, fd 3 is now TUN fd")

	unix.Close(tunFd)

	for fd := 4; fd <= 1024; fd++ {
		unix.Close(fd)
	}

	linkerPath := getLinkerPath()
	log.Printf("tun_wrapper: executing tun2socks via %s", linkerPath)
	linkerArgs := append([]string{linkerPath, tun2socksPath}, tun2socksArgs[1:]...)
	if err := syscall.Exec(linkerPath, linkerArgs, os.Environ()); err != nil {
		log.Fatalf("exec failed: %v", err)
	}
}

func receiveFdViaSocket(socketName string) (int, error) {
	sock, err := unix.Socket(unix.AF_UNIX, unix.SOCK_STREAM|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		return -1, err
	}
	defer unix.Close(sock)

	addr := &unix.SockaddrUnix{Name: "\x00" + socketName}
	if err := unix.Connect(sock, addr); err != nil {
		return -1, err
	}

	buf := make([]byte, 1)
	oob := make([]byte, unix.CmsgSpace(4))
	_, oobn, _, _, err := unix.Recvmsg(sock, buf, oob, 0)
	if err != nil {
		return -1, err
	}

	msgs, err := unix.ParseSocketControlMessage(oob[:oobn])
	if err != nil {
		return -1, err
	}

	for _, m := range msgs {
		fds, err := unix.ParseUnixRights(&m)
		if err != nil {
			return -1, err
		}
		if len(fds) > 0 {
			return fds[0], nil
		}
	}

	return -1, nil
}
