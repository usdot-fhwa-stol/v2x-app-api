package regional

import (
	"strings"
	"sync"
)

// subIndex records the subscriptions that wide-area publishes must reach but
// that MQTT matching misses: filters with a literal geohash character where a
// wide-area topic can have a placeholder. They are grouped by their area at
// level MinWideLevel, so a publish looks only at the subscriptions in its
// area.
//
// Entries follow the subscriptions: Mochi calls OnUnsubscribed for each
// filter when a client unsubscribes, when a session ends with its connection
// and when a clean start takes a session over. The index only suggests
// candidates: each is checked against the client's current subscriptions
// before use, so a stale entry is harmless.
type subIndex struct {
	mu       sync.RWMutex
	byArea   map[string]map[string]map[string]struct{} // area key -> client ID -> filters
	wildcard map[string]map[string]struct{}            // client ID -> filters with '+' in the area levels
}

func newSubIndex() *subIndex {
	return &subIndex{
		byArea:   map[string]map[string]map[string]struct{}{},
		wildcard: map[string]map[string]struct{}{},
	}
}

// indexKey says whether a subscription filter belongs in the index, and
// under which area key. wildcard is true when the filter has '+' within the
// area levels, so it can't be filed under one area.
func (l Layout) indexKey(filter string) (key string, wildcard, ok bool) {
	if strings.HasPrefix(filter, "$") {
		return "", false, false // shared subscriptions aren't expanded
	}
	p, _, ok := l.split(filter)
	if !ok || !missesPlaceholdersFrom(p.geohash, MinWideLevel) {
		return "", false, false
	}
	for _, g := range p.geohash[:MinWideLevel] {
		if g == "+" {
			return "", true, true
		}
	}
	return p.areaKey(), false, true
}

// clients returns the client map a filter is filed in, creating it if create
// is set.
func (x *subIndex) clients(key string, wildcard, create bool) map[string]map[string]struct{} {
	if wildcard {
		return x.wildcard
	}
	clients := x.byArea[key]
	if clients == nil && create {
		clients = map[string]map[string]struct{}{}
		x.byArea[key] = clients
	}
	return clients
}

func (x *subIndex) add(l Layout, clientID, filter string) {
	key, wildcard, ok := l.indexKey(filter)
	if !ok {
		return
	}
	x.mu.Lock()
	defer x.mu.Unlock()
	clients := x.clients(key, wildcard, true)
	if clients[clientID] == nil {
		clients[clientID] = map[string]struct{}{}
	}
	clients[clientID][filter] = struct{}{}
}

func (x *subIndex) remove(l Layout, clientID, filter string) {
	key, wildcard, ok := l.indexKey(filter)
	if !ok {
		return
	}
	x.mu.Lock()
	defer x.mu.Unlock()
	clients := x.clients(key, wildcard, false)
	if filters := clients[clientID]; filters != nil {
		delete(filters, filter)
		if len(filters) == 0 {
			delete(clients, clientID)
		}
	}
	if !wildcard && len(clients) == 0 {
		delete(x.byArea, key)
	}
}

// candidates calls fn for each indexed filter in an area, and for each
// filter with a wildcard in its area levels.
func (x *subIndex) candidates(key string, fn func(clientID, filter string)) {
	x.mu.RLock()
	defer x.mu.RUnlock()
	for _, clients := range []map[string]map[string]struct{}{x.byArea[key], x.wildcard} {
		for id, filters := range clients {
			for f := range filters {
				fn(id, f)
			}
		}
	}
}
