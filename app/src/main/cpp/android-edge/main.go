package main

import (
	"bufio"
	"encoding/binary"
	"errors"
	"fmt"
	"golang.org/x/sys/unix"
	"io"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
)

func ip(args ...string) error {
	out, err := exec.Command("/system/bin/ip", args...).CombinedOutput()
	if err != nil {
		return fmt.Errorf("ip %v: %s (%w)", args, strings.TrimSpace(string(out)), err)
	}
	return nil
}

// Hand off the TUN once. Only the Kotlin service owns its lifetime after startup.
func access(v4, v6, address string) error {
	const dev = "wftlan0"
	fd, err := unix.Open("/dev/tun", unix.O_RDWR|unix.O_CLOEXEC, 0)
	if err != nil {
		return err
	}
	defer unix.Close(fd)
	req, err := unix.NewIfreq(dev)
	if err != nil {
		return err
	}
	req.SetUint16(unix.IFF_TUN | unix.IFF_NO_PI | unix.IFF_TUN_EXCL)
	if err = unix.IoctlIfreq(fd, unix.TUNSETIFF, req); err != nil {
		return err
	}
	if err = ip("link", "set", dev, "mtu", "1500", "multicast", "on", "up"); err != nil {
		return err
	}
	for i, family := range []string{"-4", "-6"} {
		addr := []string{v4, v6}[i]
		parsed, _, parseErr := net.ParseCIDR(addr)
		if parseErr != nil || (parsed.To4() != nil) != (i == 0) {
			return errors.New("invalid address")
		}
		args := []string{family, "addr", "add", addr, "dev", dev, "noprefixroute"}
		if i == 1 {
			args = append(args, "nodad")
		}
		if err = ip(args...); err != nil {
			return err
		}
	}
	sock, err := unix.Socket(unix.AF_UNIX, unix.SOCK_STREAM|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		return err
	}
	defer unix.Close(sock)
	if err = unix.Connect(sock, &unix.SockaddrUnix{Name: "@" + address}); err != nil {
		return err
	}
	peer, err := unix.GetsockoptUcred(sock, unix.SOL_SOCKET, unix.SO_PEERCRED)
	if err != nil || peer.Uid != 0 || int(peer.Pid) != os.Getppid() {
		return errors.New("unexpected TUN recipient")
	}
	return unix.Sendmsg(sock, []byte{1}, unix.UnixRights(fd), nil, 0)
}

func run() error {
	if len(os.Args) < 3 {
		return errors.New("missing mode")
	}
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, syscall.SIGTERM, syscall.SIGHUP, syscall.SIGINT, syscall.SIGPIPE)
	done := make(chan error, 2)
	buf := make([]byte, 65538)
	emit := func(b []byte) error {
		if len(b) > 65535 {
			return errors.New("oversize")
		}
		binary.BigEndian.PutUint16(buf, uint16(len(b)))
		copy(buf[2:], b)
		_, e := os.Stdout.Write(buf[:len(b)+2])
		return e
	}
	var write func([]byte) error
	var cleanup func()
	var err error
	switch os.Args[1] {
	case "access":
		if len(os.Args) != 5 {
			return errors.New("missing addresses")
		}
		return access(os.Args[2], os.Args[3], os.Args[4])
	case "convert":
		uid, e := strconv.Atoi(os.Args[2])
		if e != nil || uid < 10000 {
			return errors.New("invalid uid")
		}
		if os.Getuid() == 0 {
			if e = unix.Setgroups([]int{3003}); e != nil {
				return e
			}
			if e = syscall.Setgid(uid); e != nil {
				return e
			}
			if e = syscall.Setuid(uid); e != nil {
				return e
			}
		}
		if os.Getuid() != uid {
			return errors.New("app uid required")
		}
		write, cleanup, err = convert(emit, done)
	default:
		return errors.New("invalid mode")
	}
	if err != nil {
		return err
	}
	defer cleanup()
	if _, err = os.Stdout.Write([]byte{0, 0}); err != nil {
		return err
	}
	go func() {
		reader := bufio.NewReaderSize(os.Stdin, 65536)
		var header [2]byte
		for {
			if _, e := io.ReadFull(reader, header[:]); e != nil {
				done <- e
				return
			}
			pkt := make([]byte, binary.BigEndian.Uint16(header[:]))
			if len(pkt) == 0 {
				done <- io.EOF
				return
			}
			if _, e := io.ReadFull(reader, pkt); e != nil {
				done <- e
				return
			}
			if e := write(pkt); e != nil {
				done <- e
				return
			}
		}
	}()
	select {
	case e := <-done:
		if e != io.EOF {
			return e
		}
	case <-sig:
	}
	return nil
}
func main() {
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
