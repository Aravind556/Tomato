package webhook

import (
	"testing"
	"time"
)

// The expected value was computed with openssl:
//
//	printf '%s' '1700000000.{"id":"evt_1"}' | openssl dgst -sha256 -hmac test_secret
func TestSignMatchesOpenSSL(t *testing.T) {
	got := Sign("test_secret", time.Unix(1_700_000_000, 0), []byte(`{"id":"evt_1"}`))
	want := "t=1700000000,v1=4c37aa57e00dc0b77c9d05fb2e7eef4029eaa8704fb4d1565722b3756924a01d"
	if got != want {
		t.Errorf("Sign() = %s, want %s", got, want)
	}
}

func TestAmountKeepsItsExactDigits(t *testing.T) {
	body, err := Succeeded("evt_1", "order-1", "242.50")
	if err != nil {
		t.Fatal(err)
	}
	want := `{"id":"evt_1","type":"payment.succeeded","data":{"order_id":"order-1","amount":242.50}}`
	if string(body) != want {
		t.Errorf("body = %s, want %s", body, want)
	}
}
