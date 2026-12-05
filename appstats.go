package hydra

import (
	"encoding/binary"
	"sync/atomic"
)

// Патч 40: пассивная статистика трафика приложений и блокировка QUIC.
//
// Проба на Wi-Fi показывала «YouTube ок», а приложение не работало: проба ходит по TCP маленькими пакетами,
// а YouTube — по QUIC (UDP/443) крупными. Теперь ядро само считает, что приложения отправляют и что к ним
// возвращается (UDP/443 и TCP SYN→SYN-ACK на 443). Если QUIC уходит, а ответов нет — служба включает блок QUIC:
// приложению сразу отдаётся ICMP «порт недоступен», и YouTube переходит на TCP.

var (
	appUDP443Out    uint64
	appUDP443In     uint64
	appTCP443Syn    uint64
	appTCP443SynAck uint64
	blockQUIC       int32
)

// SetBlockQUIC включает/выключает блокировку QUIC (UDP/443 приложений) без перезапуска туннеля.
func SetBlockQUIC(on bool) {
	var v int32
	if on {
		v = 1
	}
	atomic.StoreInt32(&blockQUIC, v)
}

func BlockQUICOn() bool { return atomic.LoadInt32(&blockQUIC) == 1 }

// AppStats: UDP/443 отправлено, UDP/443 получено, TCP SYN на 443 отправлено, SYN-ACK с 443 получено.
func AppStats() (udpOut, udpIn, synOut, synAckIn uint64) {
	return atomic.LoadUint64(&appUDP443Out), atomic.LoadUint64(&appUDP443In),
		atomic.LoadUint64(&appTCP443Syn), atomic.LoadUint64(&appTCP443SynAck)
}

// noteAppOut вызывается для каждого пакета из TUN. Если пакет надо заблокировать (QUIC), возвращает ICMP-ответ.
func noteAppOut(p []byte) []byte {
	if len(p) < 28 || p[0]>>4 != 4 {
		return nil
	}
	ihl := int(p[0]&0x0f) * 4
	if ihl < 20 || len(p) < ihl+8 {
		return nil
	}
	flowOut(p, ihl)
	switch p[9] {
	case 17:
		if binary.BigEndian.Uint16(p[ihl+2:]) == 443 {
			if BlockQUICOn() {
				return buildICMPv4Unreach(p)
			}
			atomic.AddUint64(&appUDP443Out, 1)
		}
	case 6:
		if len(p) >= ihl+14 && binary.BigEndian.Uint16(p[ihl+2:]) == 443 && p[ihl+13]&0x12 == 0x02 {
			atomic.AddUint64(&appTCP443Syn, 1)
		}
	}
	return nil
}

// noteAppIn вызывается для каждого пакета из туннеля к приложениям.
func noteAppIn(p []byte) {
	if len(p) < 28 || p[0]>>4 != 4 {
		return
	}
	ihl := int(p[0]&0x0f) * 4
	if ihl < 20 || len(p) < ihl+8 {
		return
	}
	flowIn(p, ihl)
	switch p[9] {
	case 17:
		if binary.BigEndian.Uint16(p[ihl:]) == 443 {
			atomic.AddUint64(&appUDP443In, 1)
		}
	case 6:
		if len(p) >= ihl+14 && binary.BigEndian.Uint16(p[ihl:]) == 443 && p[ihl+13]&0x12 == 0x12 {
			atomic.AddUint64(&appTCP443SynAck, 1)
		}
	}
}

// buildICMPv4Unreach: ICMP «порт недоступен» (тип 3, код 3) в ответ на исходящий IPv4-пакет.
func buildICMPv4Unreach(orig []byte) []byte {
	if len(orig) < 28 || orig[0]>>4 != 4 {
		return nil
	}
	ihl := int(orig[0]&0x0f) * 4
	if ihl < 20 || len(orig) < ihl+8 {
		return nil
	}
	inv := orig[:ihl+8]
	total := 20 + 8 + len(inv)
	p := make([]byte, total)
	p[0] = 0x45
	binary.BigEndian.PutUint16(p[2:], uint16(total))
	p[8] = 64
	p[9] = 1
	copy(p[12:16], orig[16:20]) // ответ «от» прежнего адресата
	copy(p[16:20], orig[12:16]) // «к» прежнему отправителю
	binary.BigEndian.PutUint16(p[10:], ipChecksum(p[:20]))
	p[20], p[21] = 3, 3
	copy(p[28:], inv)
	binary.BigEndian.PutUint16(p[22:], ipChecksum(p[20:]))
	return p
}

// Патч 42: слот «Особых подключений» зафиксировал семейство стратегий (spec). Самообучение придумывает варианты
// с произвольными ID, которые фильтр слота всё равно отбрасывает: «придумал 12 новых» на КАЖДОМ подключении и
// бесконечный рост памяти. Пока слот активен, придумывание отключено.
var slotLocked int32

func SetSlotLocked(on bool) {
	var v int32
	if on {
		v = 1
	}
	atomic.StoreInt32(&slotLocked, v)
}

func slotIsLocked() bool { return atomic.LoadInt32(&slotLocked) == 1 }

// Патч 49: «расширение слота». Слот особого подключения ограничивает стратегии семейством (wg:j4,h3…). Если все адреса
// этого семейства сейчас ведут в запрещённый дата-центр, подключаем остальные стратегии (дата-центр по-прежнему должен быть разрешённым).
var slotRelax int32

func SetSlotRelax(level int) { atomic.StoreInt32(&slotRelax, int32(level)) }

func SlotRelaxLevel() int { return int(atomic.LoadInt32(&slotRelax)) }

// SlotRelaxUp повышает уровень один раз; true, если уровень действительно изменился.
func SlotRelaxUp() bool { return atomic.CompareAndSwapInt32(&slotRelax, 0, 1) }
