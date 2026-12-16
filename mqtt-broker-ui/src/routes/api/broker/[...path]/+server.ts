import { error, json } from '@sveltejs/kit';
import type { RequestHandler } from './$types';
import { isAllowedBrokerRequest } from '$lib/brokerApi';
import { forwardBrokerRequest } from '$lib/server/brokerProxy';

const MAX_BODY_CHARS = 1_000_000;

async function handle({ request, params, url }: Parameters<RequestHandler>[0]) {
	const authorization = request.headers.get('Authorization');
	if (!authorization) throw error(401, 'Authorization header is required');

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
		authorization,
		request.method,
		segments,
		url.search,
		body,
		request.headers.get('Content-Type')
	);

	if (result.body.length === 0 && result.status >= 200 && result.status < 300) {
		return json({ ok: true });
	}

	return new Response(result.body, {
		status: result.status,
		headers: {
			'content-type': result.contentType ?? 'text/plain;charset=UTF-8'
		}
	});
}

export const GET: RequestHandler = (event) => handle(event);
export const POST: RequestHandler = (event) => handle(event);
export const DELETE: RequestHandler = (event) => handle(event);
