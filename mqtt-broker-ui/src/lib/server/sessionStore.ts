import { randomBytes } from 'node:crypto';

export const SESSION_COOKIE = 'v2x_broker_ui_session';

export type AdminSession = {
	username: string;
	accessToken: string;
	expiresAtMs: number;
};

const sessions = new Map<string, AdminSession>();

function pruneExpired(nowMs: number): void {
	for (const [id, session] of sessions) {
		if (session.expiresAtMs <= nowMs) {
			sessions.delete(id);
		}
	}
}

export function createSession(
	username: string,
	accessToken: string,
	expiresInSeconds: number,
	nowMs = Date.now()
): { id: string; maxAgeSeconds: number } {
	pruneExpired(nowMs);
	const ttlSeconds = Math.max(1, Math.floor(expiresInSeconds));
	const id = randomBytes(32).toString('base64url');
	sessions.set(id, {
		username,
		accessToken,
		expiresAtMs: nowMs + ttlSeconds * 1000
	});
	return { id, maxAgeSeconds: ttlSeconds };
}

export function getSession(id: string | undefined, nowMs = Date.now()): AdminSession | null {
	if (!id) return null;
	const session = sessions.get(id);
	if (!session) return null;
	if (session.expiresAtMs <= nowMs) {
		sessions.delete(id);
		return null;
	}
	return session;
}

export function deleteSession(id: string | undefined): void {
	if (id) sessions.delete(id);
}

export function clearAllSessionsForTest(): void {
	sessions.clear();
}
