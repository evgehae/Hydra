package hydra
import ("testing";"encoding/binary";"net")
func mk(flags byte, sp, dp uint16, seq, ack uint32, payload int) []byte {
	p := make([]byte, 40+payload)
	p[0]=0x45; binary.BigEndian.PutUint16(p[2:], uint16(len(p))); p[8]=64; p[9]=6
	copy(p[12:16], []byte{10,0,0,2}); copy(p[16:20], []byte{1,2,3,4})
	binary.BigEndian.PutUint16(p[10:], ipChecksum(p[:20]))
	t := p[20:]
	binary.BigEndian.PutUint16(t[0:], sp); binary.BigEndian.PutUint16(t[2:], dp)
	binary.BigEndian.PutUint32(t[4:], seq); binary.BigEndian.PutUint32(t[8:], ack)
	t[12]=5<<4; t[13]=flags
	return p
}
func TestGuard(t *testing.T){
	var g staleGuard
	if g.check(mk(0x02,1000,443,1,0,0))!=nil {t.Fatal("syn")}
	if g.check(mk(0x10,1000,443,2,5,0))!=nil {t.Fatal("known flow")}
	r := g.check(mk(0x18,2000,443,100,777,10))
	if r==nil {t.Fatal("expected rst")}
	tt := r[20:]
	if tt[13]!=0x04 || binary.BigEndian.Uint32(tt[4:])!=777 {t.Fatal("rst fields")}
	if binary.BigEndian.Uint16(tt[0:])!=443 || binary.BigEndian.Uint16(tt[2:])!=2000 {t.Fatal("ports")}
	// checksum verify: recompute over segment with checksum included -> 0
	seg := append([]byte{}, tt...)
	got := binary.BigEndian.Uint16(seg[16:]); binary.BigEndian.PutUint16(seg[16:],0)
	if got != tcpChecksum(net.IP(r[12:16]), net.IP(r[16:20]), seg) {t.Fatal("tcp csum")}
	if g.check(mk(0x18,2000,443,100,777,10))!=nil {t.Fatal("rate limit")}
	r2 := g.check(mk(0x10,3000,443,50,0,0)) // ack без ACK-поля? флаг 0x10 есть
	if r2==nil || r2[20+13]!=0x04 {t.Fatal("ack-only rst")}
	r3 := g.check(mk(0x08,3001,443,50,0,5)) // PSH без ACK
	if r3==nil || r3[20+13]!=0x14 || binary.BigEndian.Uint32(r3[20+8:])!=55 {t.Fatal("rst+ack")}
}
