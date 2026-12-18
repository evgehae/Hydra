package hydra

import (
	"encoding/binary"
	"testing"
)

func TestMtReqPQ(t *testing.T) {
	p := mtReqPQ()
	if len(p) != 48 || p[0] != 0xee || p[3] != 0xee {
		t.Fatalf("заголовок транспорта: %x", p[:8])
	}
	if binary.LittleEndian.Uint32(p[4:]) != 40 {
		t.Fatal("длина пакета")
	}
	if binary.LittleEndian.Uint64(p[8:]) != 0 { // auth_key_id = 0 (нешифрованное сообщение)
		t.Fatal("auth_key_id")
	}
	if binary.LittleEndian.Uint64(p[16:])&3 != 0 { // message_id клиента кратен 4
		t.Fatal("message_id")
	}
	if binary.LittleEndian.Uint32(p[24:]) != 20 || binary.LittleEndian.Uint32(p[28:]) != 0xbe7e8ef1 {
		t.Fatal("тело запроса")
	}
}
