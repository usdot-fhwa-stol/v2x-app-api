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

/** Exchange an operator's Keycloak credentials at v2x-app-api /auth/token. */
export async function authenticateOperator(username: string, password: string): Promise<ParsedToken> {
	const { apiBaseUrl } = getBrokerUiConfig();
	const payload = JSON.stringify({ username, password });

	let response: Response;
	try {
		response = await upstreamFetch(buildAuthUrl(apiBaseUrl), {
			method: 'POST',
			headers: {
				'Content-Type': 'application/json',
				Accept: 'application/json'
			},
			body: payload
		});
	} catch (e) {
		const message = e instanceof Error ? e.message : 'Upstream request failed';
		throw error(502, `Auth request failed: ${message}`);
	}

	if (!response.ok) {
		const text = await response.text();
		throw error(response.status === 401 || response.status === 403 ? response.status : 401, text || 'Invalid credentials');
	}

	return parseTokenResponse(await response.json());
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

	let response: Response;
	try {
		response = await upstreamFetch(url, {
			method,
			headers,
			body: body ? body : undefined
		});
	} catch (e) {
		const message = e instanceof Error ? e.message : 'Upstream request failed';
		throw error(502, `Broker request failed: ${message}`);
	}

	return {
		status: response.status,
		body: await response.text(),
		contentType: response.headers.get('content-type')
	};
}
