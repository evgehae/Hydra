package hydra

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"math/rand"
	"net"
	"sync/atomic"
	"time"
)

// Патч 90: честная проверка Telegram. SYN-ACK от дата-центра ничего не доказывает: на выходе HEL (14.12) DC2 и DC4
// принимали TCP и молчали на данные, а карта показывала «TG ✔». Здесь шлём настоящий незашифрованный
// запрос req_pq_multi (транспорт intermediate, 0xeeeeeeee); живой DC отвечает resPQ (~100 Б) без всяких ключей.
const mtWant = 32

func mtReqPQ() []byte {
	body := make([]byte, 40)
	mid := uint64(time.Now().Unix()) << 32 // message_id клиента: время в старших 32 битах, младшие 2 бита нули
	binary.LittleEndian.PutUint64(body[8:], mid)
	binary.LittleEndian.PutUint32(body[16:], 20)
	binary.LittleEndian.PutUint32(body[20:], 0xbe7e8ef1) // req_pq_multi
	for i := 24; i < 40; i++ {
		body[i] = byte(rand.Intn(256))
	}
	out := make([]byte, 8+40)
	copy(out, []byte{0xee, 0xee, 0xee, 0xee})
	binary.LittleEndian.PutUint32(out[4:], 40)
	copy(out[8:], body)
	return out
}

func (d *attemptDev) mtProbeTo(ctx context.Context, dst net.IP, timeout time.Duration) (time.Duration, int, error) {
	d.tcpMu.Lock()
	defer d.tcpMu.Unlock()
	e := d.e
	p := &tlsProbe{
		dst:   dst,
		dport: 443,
		sport: uint16(41000 + rand.Intn(20000)),
		isn:   rand.Uint32(),
		segs:  map[uint32]int{},
		ackc:  make(chan struct{}, 1),
		datac: make(chan struct{}, 1),
	}
	d.tlsp.Store(p)
	defer d.tlsp.Store(nil)
	nid := func() uint16 { return uint16(atomic.AddUint32(&e.nextID, 1)) }
	push := func(pkt []byte) error {
		if pkt == nil {
			return errors.New("нет IPv4-адреса туннеля")
		}
		select {
		case d.probeQ <- pkt:
			return nil
		case <-time.After(400 * time.Millisecond): // патч 44: очередь забита — ждём, а не считаем сервис мёртвым
			return errors.New("очередь проб переполнена")
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	t0 := time.Now()
	if err := push(BuildTCPSynTo(e.cfg.LocalIP, dst, p.sport, 443, p.isn, nid())); err != nil {
		return 0, 0, err
	}
	deadline := time.After(timeout)
	retry := time.After(timeout / 4)
	// 1) ждём SYN-ACK (один повтор SYN)
	for done := false; !done; {
		select {
		case <-p.ackc:
			done = true
		case <-retry:
			retry = nil
			_ = push(BuildTCPSynTo(e.cfg.LocalIP, dst, p.sport, 443, p.isn, nid()))
		case <-deadline:
			return 0, 0, errors.New("нет SYN-ACK")
		case <-ctx.Done():
			return 0, 0, ctx.Err()
		}
	}
	// 2) ACK + ClientHello одним сегментом
	hello := mtReqPQ()
	sendHello := func() {
		_ = push(buildTCPData(e.cfg.LocalIP, dst, p.sport, 443, p.isn+1, p.srvISN+1, 0x18, nid(), hello))
	}
	sendHello()
	defer func() {
		if rst := BuildTCPRstTo(e.cfg.LocalIP, dst, p.sport, 443, p.isn+1+uint32(len(hello)), nid()); rst != nil {
			_ = push(rst)
		}
	}()
	resend := time.After(1500 * time.Millisecond)
	for {
		total, rst := p.state()
		if total >= mtWant {
			return time.Since(t0), total, nil // DC ответил (resPQ): Telegram по этому пути живой
		}
		if rst && total == 0 {
			return 0, 0, errors.New("сервер сбросил соединение после запроса MTProto (RST)")
		}
		select {
		case <-p.datac:
		case <-resend:
			resend = nil
			if t, _ := p.state(); t == 0 {
				sendHello()
			}
		case <-deadline:
			total, _ = p.state()
			if total == 0 {
				return 0, 0, errors.New("SYN-ACK есть, но на запрос MTProto сервер молчит: Telegram с этого выхода не работает")
			}
			return 0, total, fmt.Errorf("пришло лишь %d Б ответа MTProto (нужно ≥%d)", total, mtWant)
		case <-ctx.Done():
			return 0, 0, ctx.Err()
		}
	}
}
