package api

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net/http"
	"strings"
)

// Track follows an order's live stream and calls handle for every event, until the server ends the stream
// (nil) or the connection breaks (an error).
func (c *Client) Track(ctx context.Context, token, orderID string, handle func(event, data string)) error {
	req, err := http.NewRequestWithContext(ctx, "GET", c.base+"/api/orders/"+orderID+"/track", nil)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Accept", "text/event-stream")
	res, err := c.streams.Do(req)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return fmt.Errorf("track: HTTP %d", res.StatusCode)
	}
	return readEvents(res.Body, handle)
}

// readEvents parses Server-Sent Events: "event:" and "data:" lines, a blank line ends each event, and lines
// starting with ":" are comments (the heartbeat).
func readEvents(r io.Reader, handle func(event, data string)) error {
	var event, data string
	lines := bufio.NewScanner(r)
	for lines.Scan() {
		line := lines.Text()
		if line == "" {
			if data != "" {
				handle(event, data)
			}
			event, data = "", ""
		} else if v, ok := strings.CutPrefix(line, "event:"); ok {
			event = strings.TrimSpace(v)
		} else if v, ok := strings.CutPrefix(line, "data:"); ok {
			data += strings.TrimSpace(v)
		}
	}
	return lines.Err()
}
