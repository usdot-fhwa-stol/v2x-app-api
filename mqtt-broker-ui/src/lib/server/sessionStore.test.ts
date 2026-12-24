import { afterEach, describe, expect, it } from 'vitest';
import { clearAllSessionsForTest, createSession, deleteSession, getSession } from './sessionStore';

afterEach(() => {
	clearAllSessionsForTest();
});

describe('sessionStore', () => {
	it('creates, retrieves, and deletes server-side admin sessions', () => {
		const now = 1_000_000;
		const { id, maxAgeSeconds } = createSession('alice', 'secret-jwt', 300, now);
		expect(id.length).toBeGreaterThanOrEqual(32);
		expect(maxAgeSeconds).toBe(300);

		const s = getSession(id, now + 1000);
		expect(s?.username).toBe('alice');
		expect(s?.accessToken).toBe('secret-jwt');

		deleteSession(id);
		expect(getSession(id, now + 1000)).toBeNull();
	});

	it('evicts expired sessions on lookup', () => {
		const now = 1_000_000;
		const { id } = createSession('alice', 'secret-jwt', 60, now);
		expect(getSession(id, now + 60_000)).toBeNull();
	});
});
