import { error } from '@sveltejs/kit';
import { buildAuthUrl, parseTokenResponse, type ParsedToken } from '$lib/auth';
import { brokerUpstreamUrl } from '$lib/brokerApi';
import { getBrokerUiConfig } from '$lib/server/brokerConfig';
import { upstreamFetch } from '$lib/server/upstreamFetch';

export type BrokerUpstreamResult = {
	status: number;
	body: string;
	contentType: string | null;
};

const UPSTREAM_TIMEOUT_MS = 15_000;
/** The broker may take 30 seconds to reload its configuration, and the API waits for it. */
const RELOAD_TIMEOUT_MS = 60_000;

async function callUpstream(label: string, url: string, init: RequestInit, timeoutMs: number): Promise<Response> {
	const signal = AbortSignal.timeout(timeoutMs);
	try {
		return await upstreamFetch(url, { ...init, signal });
	} catch (e) {
		if (signal.aborted) {
			throw error(504, `${label} timed out after ${timeoutMs / 1000} seconds`);
		}
		const message = e instanceof Error ? e.message : 'Upstream request failed';
		throw error(502, `${label} failed: ${message}`);
	}
}

/** Exchange an operator's Keycloak credentials at v2x-app-api /auth/token. */
export async function authenticateOperator(username: string, password: string): Promise<ParsedToken> {
	const { apiBaseUrl } = getBrokerUiConfig();
	const payload = JSON.stringify({ username, password });

	const response = await callUpstream(
		'Auth request',
		buildAuthUrl(apiBaseUrl),
		{
			method: 'POST',
			headers: {
				'Content-Type': 'application/json',
				Accept: 'application/json'
			},
			body: payload
		},
		UPSTREAM_TIMEOUT_MS
	);

	if (!response.ok) {
		const text = await response.text();
		// Keycloak also answers 401 when the API's own client credentials are wrong.
		const clientRefused = /(invalid|unauthorized)_client/.test(text);
		const userRefused = response.status === 401 || response.status === 403 || text.includes('invalid_grant');
		if (userRefused && !clientRefused) throw error(401, 'Invalid username or password');
		throw error(502, `Sign-in is unavailable: the API or Keycloak answered HTTP ${response.status}`);
	}

	try {
		return parseTokenResponse(await response.json());
	} catch {
		throw error(502, 'Sign-in is unavailable: the API answered without a token');
	}
}

/**
 * Forward one allowlisted broker admin call to v2x-app-api using the operator's
 * server-side bearer token.
 */
export async function forwardBrokerRequest(
	accessToken: string,
	method: string,
	segments: string[],
	search: string,
	body: string | undefined,
	contentType: string | null
): Promise<BrokerUpstreamResult> {
	const { apiBaseUrl } = getBrokerUiConfig();
	const url = brokerUpstreamUrl(apiBaseUrl, segments, search);
	const headers: Record<string, string> = {
		Authorization: `Bearer ${accessToken}`,
		Accept: 'application/json, text/plain'
	};
	if (contentType && body) headers['Content-Type'] = contentType;

	const response = await callUpstream(
		'Broker request',
		url,
		{
			method,
			headers,
			body: body || undefined
		},
		segments[0] === 'reload' ? RELOAD_TIMEOUT_MS : UPSTREAM_TIMEOUT_MS
	);

	return {
		status: response.status,
		body: await response.text(),
		contentType: response.headers.get('content-type')
	};
}
