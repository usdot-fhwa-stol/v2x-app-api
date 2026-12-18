import { error, json } from '@sveltejs/kit';
import type { RequestHandler } from './$types';
import { shouldUseSecureCookie } from '$lib/server/brokerConfig';
import { authenticateOperator } from '$lib/server/brokerProxy';
import { createSession, deleteSession, SESSION_COOKIE } from '$lib/server/sessionStore';

export const POST: RequestHandler = async ({ request, cookies, url }) => {
	let payload: unknown;
	try {
		payload = await request.json();
	} catch {
		throw error(400, 'Invalid JSON body');
	}

	const rec = payload && typeof payload === 'object' ? (payload as Record<string, unknown>) : {};
	const username = typeof rec.username === 'string' ? rec.username.trim() : '';
	const password = typeof rec.password === 'string' ? rec.password : '';
	if (!username || !password) {
		throw error(400, 'Username and password are required');
	}

	const parsed = await authenticateOperator(username, password);
	deleteSession(cookies.get(SESSION_COOKIE));
	const { id, maxAgeSeconds } = createSession(username, parsed.accessToken, parsed.expiresInSeconds);

	cookies.set(SESSION_COOKIE, id, {
		path: '/',
		httpOnly: true,
		sameSite: 'lax',
		secure: shouldUseSecureCookie(url, request),
		maxAge: maxAgeSeconds
	});

	return json({ ok: true, username });
};
