export const DEFAULT_API_BASE = 'http://v2x-app-api:8080';

/** Upstream token endpoint on v2x-app-api. */
export const AUTH_PATH = '/auth/token';

/** Same-origin browser endpoint for acquiring an access token via server-side credentials. */
export const BROKER_BROWSER_TOKEN_PATH = '/api/token';

/** Fallback access-token lifetime when the response omits expires_in. */
export const DEFAULT_ACCESS_TOKEN_TTL_SECONDS = 300;

export function normalizeApiBaseUrl(input: string | undefined | null): string {
	const trimmed = (input ?? '').trim();
	if (!trimmed) return DEFAULT_API_BASE;
	return trimmed.replace(/\/+$/, '');
}

export function validateApiBaseUrl(input: string | undefined | null): string {
	const normalized = normalizeApiBaseUrl(input);
	try {
		const url = new URL(normalized);
		if (url.protocol !== 'http:' && url.protocol !== 'https:') {
			throw new Error('API base URL must use http or https');
		}
		return normalized;
	} catch (e) {
		if (e instanceof Error && e.message.includes('http')) throw e;
		throw new Error('Invalid API base URL');
	}
}

export function buildAuthUrl(baseUrl: string): string {
	return `${normalizeApiBaseUrl(baseUrl)}${AUTH_PATH}`;
}

export type ParsedToken = {
	accessToken: string;
	refreshToken: string | null;
	expiresInSeconds: number;
	refreshExpiresInSeconds: number | null;
};

function remainingSecondsFromJwt(token: string): number | null {
	try {
		const parts = token.split('.');
		if (parts.length < 2) return null;
		const payload = parts[1].replace(/-/g, '+').replace(/_/g, '/');
		const padded = payload + '='.repeat((4 - (payload.length % 4)) % 4);
		const json = JSON.parse(atob(padded)) as { exp?: unknown };
		if (typeof json.exp !== 'number') return null;
		return json.exp - Math.floor(Date.now() / 1000);
	} catch {
		return null;
	}
}

function positiveInt(value: unknown): number | null {
	const n = typeof value === 'number' ? value : Number(value);
	if (!Number.isFinite(n) || n <= 0) return null;
	return Math.floor(n);
}

/** Parse Keycloak TokenPostResponse (access_token, expires_in, refresh_token, ...). */
export function parseTokenResponse(data: unknown): ParsedToken {
	if (typeof data === 'string' && data.trim()) {
		const remaining = remainingSecondsFromJwt(data);
		return {
			accessToken: data,
			refreshToken: null,
			expiresInSeconds: remaining && remaining > 0 ? remaining : DEFAULT_ACCESS_TOKEN_TTL_SECONDS,
			refreshExpiresInSeconds: null
		};
	}

	if (!data || typeof data !== 'object') {
		throw new Error('No token found in response');
	}

	const rec = data as Record<string, unknown>;
	const accessToken =
		(typeof rec.access_token === 'string' && rec.access_token) ||
		(typeof rec.token === 'string' && rec.token) ||
		(typeof rec.jwt === 'string' && rec.jwt) ||
		null;
	if (!accessToken) {
		throw new Error('No token found in response: ' + JSON.stringify(data));
	}

	const refreshToken = typeof rec.refresh_token === 'string' && rec.refresh_token ? rec.refresh_token : null;
	const fromExpiresIn = positiveInt(rec.expires_in);
	const fromJwt = remainingSecondsFromJwt(accessToken);
	const expiresInSeconds =
		fromExpiresIn ?? (fromJwt && fromJwt > 0 ? fromJwt : DEFAULT_ACCESS_TOKEN_TTL_SECONDS);

	return {
		accessToken,
		refreshToken,
		expiresInSeconds,
		refreshExpiresInSeconds: positiveInt(rec.refresh_expires_in)
	};
}

/**
 * Delay before refreshing an access token (~15% early, capped at 60s) so API calls
 * never use an expired JWT.
 */
export function tokenRefreshDelayMs(expiresInSeconds: number): number {
	const ttl = Math.max(1, expiresInSeconds);
	const skewSeconds = Math.min(60, Math.max(10, ttl * 0.15));
	return Math.max(5_000, (ttl - skewSeconds) * 1000);
}
