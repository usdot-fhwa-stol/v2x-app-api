import { json } from '@sveltejs/kit';
import type { RequestHandler } from './$types';
import { sessionCookieOptions } from '$lib/server/brokerConfig';
import { deleteSession, SESSION_COOKIE } from '$lib/server/sessionStore';

export const POST: RequestHandler = ({ cookies }) => {
	deleteSession(cookies.get(SESSION_COOKIE));
	cookies.delete(SESSION_COOKIE, sessionCookieOptions());
	return json({ ok: true });
};
