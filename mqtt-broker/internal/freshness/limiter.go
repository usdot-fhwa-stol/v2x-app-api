package freshness

import (
	"hash/maphash"
	"time"
)

const (
	reportInterval = time.Minute
	// maxReports bounds the memory of the limiter and the reports of all clients
	// together in one interval, maxClientReports those of one client. The second
	// keeps a client that varies its topics from using up the reports of the others.
	maxReports       = 10000
	maxClientReports = 100
)

type report struct {
	key, client uint64
	at          time.Time
}

// reportLimiter allows one report per client ID, topic and reason in each
// interval. At a bound it refuses reports that it would otherwise allow, until
// older ones expire. It holds hashes, because client IDs and topics can be 64 KiB
// long. It isn't safe for concurrent use.
type reportLimiter struct {
	seed    maphash.Seed
	seen    map[uint64]struct{}
	clients map[uint64]int // reports in seen by client
	order   []report       // reports in seen, oldest first
}

func newReportLimiter() *reportLimiter {
	return &reportLimiter{seed: maphash.MakeSeed(), seen: map[uint64]struct{}{}, clients: map[uint64]int{}}
}

func (l *reportLimiter) allow(clientID, topic, reason string, now time.Time) bool {
	for len(l.order) > 0 && now.Sub(l.order[0].at) >= reportInterval {
		oldest := l.order[0]
		l.order = l.order[1:]
		delete(l.seen, oldest.key)
		if l.clients[oldest.client]--; l.clients[oldest.client] == 0 {
			delete(l.clients, oldest.client)
		}
	}
	key := maphash.Comparable(l.seed, [3]string{clientID, topic, reason})
	client := maphash.String(l.seed, clientID)
	if _, ok := l.seen[key]; ok || len(l.seen) >= maxReports || l.clients[client] >= maxClientReports {
		return false
	}
	l.seen[key] = struct{}{}
	l.clients[client]++
	l.order = append(l.order, report{key: key, client: client, at: now})
	return true
}
