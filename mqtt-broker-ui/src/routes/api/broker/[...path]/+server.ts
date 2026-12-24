import { error, json } from '@sveltejs/kit';
import type { RequestHandler } from './$types';
import { isAllowedBrokerRequest } from '$lib/brokerApi';
import { sessionCookieOptions } from '$lib/server/brokerConfig';
import { forwardBrokerRequest } from '$lib/server/brokerProxy';
import { deleteSession, getSession, SESSION_COOKIE } from '$lib/server/sessionStore';

const MAX_BODY_CHARS = 1_000_000;

async function handle({ request, params, url, cookies }: Parameters<RequestHandler>[0]) {
	const sessionId = cookies.get(SESSION_COOKIE);
	const session = getSession(sessionId);
	if (!session) {
		throw error(401, 'Authentication required');
	}

	const segments = (params.path ?? '').split('/').filter((segment) => segment.length > 0);
	if (!isAllowedBrokerRequest(request.method, segments)) {
		throw error(404, 'Unknown broker path');
	}

	let body: string | undefined;
	if (request.method === 'POST') {
		body = await request.text();
		if (body.length > MAX_BODY_CHARS) throw error(413, 'Body too large');
	}

	const result = await forwardBrokerRequest(
		session.accessToken,
		request.method,
		segments,
		url.search,
		body,
		request.headers.get('Content-Type')
	);

	if (result.status === 401) {
		deleteSession(sessionId);
		cookies.delete(SESSION_COOKIE, sessionCookieOptions());
	}

	if (result.body.length === 0 && result.status >= 200 && result.status < 300) {
		return json({ ok: true });
	}

	return new Response(result.body, {
		status: result.status,
		headers: {
			'content-type': result.contentType ?? 'text/plain;charset=UTF-8',
			'cache-control': 'no-store',
			'x-content-type-options': 'nosniff'
		}
	});
}

export const GET: RequestHandler = (event) => handle(event);
export const POST: RequestHandler = (event) => handle(event);
export const DELETE: RequestHandler = (event) => handle(event);
