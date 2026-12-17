import { json } from '@sveltejs/kit';
import type { RequestHandler } from './$types';
import { getSession, SESSION_COOKIE } from '$lib/server/sessionStore';

export const GET: RequestHandler = async ({ cookies }) => {
	const session = getSession(cookies.get(SESSION_COOKIE));
	if (!session) {
		return json({ authenticated: false, username: null });
	}
	return json({ authenticated: true, username: session.username });
};
