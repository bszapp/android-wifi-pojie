package main

import (
	"context"
	"errors"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"gvisor.dev/gvisor/pkg/waiter"
	"io"
	"net"
	"strconv"
	"time"
)

// The caller dropped its privileges before opening sockets. No physical
// interface is pinned, so Android applies this application's VPN policy.
func dial(proto string, id stack.TransportEndpointID) (net.Conn, error) {
	ip := net.IP(id.LocalAddress.AsSlice())
	if !ip.IsGlobalUnicast() {
		return nil, errors.New("non-unicast destination")
	}
	return net.DialTimeout(proto, net.JoinHostPort(ip.String(), strconv.Itoa(int(id.LocalPort))), 12*time.Second)
}

func stream(req *tcp.ForwarderRequest) {
	remote, e := dial("tcp", req.ID())
	if e != nil {
		req.Complete(true)
		return
	}
	defer remote.Close()
	var w waiter.Queue
	ep, err := req.CreateEndpoint(&w)
	req.Complete(err != nil)
	if err != nil {
		return
	}
	local := gonet.NewTCPConn(&w, ep)
	defer local.Close()
	done := make(chan struct{})
	go func() {
		io.Copy(remote, local)
		remote.(*net.TCPConn).CloseWrite()
		close(done)
	}()
	io.Copy(local, remote)
	local.CloseWrite()
	local.SetReadDeadline(time.Now().Add(30 * time.Second))
	<-done
}

func datagrams(req *udp.ForwarderRequest) {
	var w waiter.Queue
	ep, err := req.CreateEndpoint(&w)
	if err != nil {
		return
	}
	local := gonet.NewUDPConn(&w, ep)
	id := req.ID()
	go func() {
		defer local.Close()
		remote, e := dial("udp", id)
		if e != nil {
			return
		}
		defer remote.Close()
		copyPackets := func(a, b net.Conn) {
			buf := make([]byte, 65535)
			for {
				n, e := a.Read(buf)
				if e != nil {
					return
				}
				if _, e = b.Write(buf[:n]); e != nil {
					return
				}
				remote.SetReadDeadline(time.Now().Add(2 * time.Minute))
			}
		}
		remote.SetReadDeadline(time.Now().Add(2 * time.Minute))
		go func() { copyPackets(local, remote); remote.Close() }()
		copyPackets(remote, local)
	}()
}

func convert(emit func([]byte) error, done chan error) (func([]byte) error, func(), error) {
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})
	ch := channel.New(512, 1500, "")
	for _, err := range []tcpip.Error{s.CreateNIC(1, ch), s.SetPromiscuousMode(1, true), s.SetSpoofing(1, true)} {
		if err != nil {
			return nil, nil, errors.New(err.String())
		}
	}
	s.SetRouteTable([]tcpip.Route{{Destination: header.IPv4EmptySubnet, NIC: 1}, {Destination: header.IPv6EmptySubnet, NIC: 1}})
	s.SetTransportProtocolHandler(tcp.ProtocolNumber, tcp.NewForwarder(s, 0, 256, stream).HandlePacket)
	s.SetTransportProtocolHandler(udp.ProtocolNumber, udp.NewForwarder(s, datagrams).HandlePacket)
	ctx, cancel := context.WithCancel(context.Background())
	go func() {
		for {
			pkt := ch.ReadContext(ctx)
			if pkt == nil {
				return
			}
			b := pkt.ToView()
			e := emit(b.AsSlice())
			b.Release()
			pkt.DecRef()
			if e != nil {
				done <- e
				return
			}
		}
	}()
	return func(data []byte) error {
		if len(data) < 20 {
			return nil
		}
		proto := ipv4.ProtocolNumber
		if data[0]>>4 == 6 {
			proto = ipv6.ProtocolNumber
		}
		p := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(data)})
		ch.InjectInbound(proto, p)
		p.DecRef()
		return nil
	}, func() { cancel(); s.Close() }, nil
}
