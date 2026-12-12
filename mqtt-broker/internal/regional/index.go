package regional

import (
	"strings"
	"sync"
)

// subIndex records the subscriptions that wide-area publishes must reach but
// that MQTT matching misses: filters with a literal geohash character where a
// wide-area topic can have a placeholder. They are grouped by their area at
// the minimum wide-area level, so a publish looks only at the subscriptions
// in its area.
//
// The index only suggests candidates: each is checked against the client's
// current subscriptions before use, so a stale entry (a session taken over or
// restarted with a clean start) is harmless.
type subIndex struct {
	mu       sync.RWMutex
	byArea   map[string]map[string]map[string]struct{} // area key -> client ID -> filters
	wildcard map[string]map[string]struct{}            // client ID -> filters with a wildcard inside the area key
	areas    map[string]map[string]struct{}            // client ID -> its area keys, for removeClient
}

func newSubIndex() *subIndex {
	return &subIndex{
		byArea:   map[string]map[string]map[string]struct{}{},
		wildcard: map[string]map[string]struct{}{},
		areas:    map[string]map[string]struct{}{},
	}
}

// indexKey says whether a subscription filter belongs in the index, and
// under which area key. wildcard is true when the filter has '+' within the
// area key's levels, so it can't be filed under one area.
func (l Layout) indexKey(filter string) (key string, wildcard, ok bool) {
	if !l.Enabled() || strings.HasPrefix(filter, "$") {
		return "", false, false // shared subscriptions aren't expanded
	}
	p, ok := l.split(filter)
	if !ok || len(p.geohash) <= l.MinWideLevel || containsHash(p.geohash[:l.MinWideLevel]) {
		return "", false, false // '#' at or before the area already matches every placeholder
	}
	literal := false
	for _, g := range p.geohash[l.MinWideLevel:] {
		if g != "+" && g != "#" {
			literal = true
		}
	}
	if !literal {
		return "", false, false // '+' and '#' already match the placeholders
	}
	for _, g := range p.geohash[:l.MinWideLevel] {
		if g == "+" {
			return "", true, true
		}
	}
	return p.head + strings.Join(p.geohash[:l.MinWideLevel], "/"), false, true
}

// areaKey returns the area key of a wide-area topic name.
func (l Layout) areaKey(topic string) string {
	p, ok := l.split(topic)
	if !ok {
		return ""
	}
	return p.head + strings.Join(p.geohash[:l.MinWideLevel], "/")
}

func (x *subIndex) add(l Layout, clientID, filter string) {
	key, wildcard, ok := l.indexKey(filter)
	if !ok {
		return
	}
	x.mu.Lock()
	defer x.mu.Unlock()
	clients := x.wildcard
	if !wildcard {
		clients = x.byArea[key]
		if clients == nil {
			clients = map[string]map[string]struct{}{}
			x.byArea[key] = clients
		}
		if x.areas[clientID] == nil {
			x.areas[clientID] = map[string]struct{}{}
		}
		x.areas[clientID][key] = struct{}{}
	}
	filters := clients[clientID]
	if filters == nil {
		filters = map[string]struct{}{}
		clients[clientID] = filters
	}
	filters[filter] = struct{}{}
}

func (x *subIndex) remove(l Layout, clientID, filter string) {
	key, wildcard, ok := l.indexKey(filter)
	if !ok {
		return
	}
	x.mu.Lock()
	defer x.mu.Unlock()
	clients := x.wildcard
	if !wildcard {
		clients = x.byArea[key]
	}
	if filters := clients[clientID]; filters != nil {
		delete(filters, filter)
		if len(filters) == 0 {
			delete(clients, clientID)
			if !wildcard {
				delete(x.areas[clientID], key)
			}
		}
	}
	if !wildcard && len(clients) == 0 {
		delete(x.byArea, key)
	}
}

// removeClient drops every entry of a client.
func (x *subIndex) removeClient(clientID string) {
	x.mu.Lock()
	defer x.mu.Unlock()
	delete(x.wildcard, clientID)
	for key := range x.areas[clientID] {
		if clients := x.byArea[key]; clients != nil {
			delete(clients, clientID)
			if len(clients) == 0 {
				delete(x.byArea, key)
			}
		}
	}
	delete(x.areas, clientID)
}

// candidates calls fn for each indexed filter in an area, and for each
// filter with a wildcard in its area levels.
func (x *subIndex) candidates(key string, fn func(clientID, filter string)) {
	x.mu.RLock()
	defer x.mu.RUnlock()
	for id, filters := range x.byArea[key] {
		for f := range filters {
			fn(id, f)
		}
	}
	for id, filters := range x.wildcard {
		for f := range filters {
			fn(id, f)
		}
	}
}
