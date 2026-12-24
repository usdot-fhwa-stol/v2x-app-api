package regional

import "sync"

// areaKey names an area. geohash has a leading '/' and one level per character.
// It is empty for all areas of this prefix and precision, which holds what
// can't be filed under one area.
type areaKey struct {
	prefix    string
	precision int
	geohash   string
}

func (k areaKey) all() areaKey {
	k.geohash = ""
	return k
}

// subscription is one client's filter.
type subscription struct{ clientID, filter string }

// index groups values by area, so that a publish looks only at the
// subscriptions inside its area, and a subscription only at the retained
// messages of the areas around it.
//
// It only suggests candidates. Each is checked against the client's current
// subscriptions or the retained messages before use, so a stale entry is
// harmless.
type index[V comparable] struct {
	mu     sync.RWMutex
	byArea map[areaKey]map[V]struct{}
}

func newIndex[V comparable]() *index[V] {
	return &index[V]{byArea: map[areaKey]map[V]struct{}{}}
}

// set files v under the keys when present returns true, and removes it
// otherwise. present runs under the index's lock, so of two concurrent calls
// for v the later one sees the final state.
func (x *index[V]) set(v V, present func() bool, keys ...areaKey) {
	if len(keys) == 0 {
		return
	}
	x.mu.Lock()
	defer x.mu.Unlock()
	add := present()
	for _, key := range keys {
		values := x.byArea[key]
		if !add {
			delete(values, v)
			if len(values) == 0 {
				delete(x.byArea, key)
			}
			continue
		}
		if values == nil {
			values = map[V]struct{}{}
			x.byArea[key] = values
		}
		values[v] = struct{}{}
	}
}

// each calls fn for every value filed under the keys.
func (x *index[V]) each(fn func(V), keys ...areaKey) {
	x.mu.RLock()
	defer x.mu.RUnlock()
	for _, key := range keys {
		for v := range x.byArea[key] {
			fn(v)
		}
	}
}
