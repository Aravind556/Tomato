package api

import (
	"slices"
	"strings"
	"testing"
)

func TestReadEvents(t *testing.T) {
	stream := "event:snapshot\ndata:{\"status\":\"READY\"}\n\n: heartbeat\n\nevent: eta\ndata: {\"eta_seconds\":60}\n\n"
	var got []string
	err := readEvents(strings.NewReader(stream), func(event, data string) { got = append(got, event+" "+data) })
	if err != nil {
		t.Fatal(err)
	}
	want := []string{`snapshot {"status":"READY"}`, `eta {"eta_seconds":60}`}
	if !slices.Equal(got, want) {
		t.Errorf("events = %q, want %q", got, want)
	}
}
