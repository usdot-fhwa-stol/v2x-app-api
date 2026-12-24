// @vitest-environment node
import { createServer, type RequestListener, type Server } from 'node:http';
import type { AddressInfo } from 'node:net';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { clearAllSessionsForTest, createSession, getSession, SESSION_COOKIE } from '$lib/server/sessionStore';
import { POST as login } from './auth/login/+server';
import { POST as logout } from './auth/logout/+server';
import { GET, POST } from './broker/[...path]/+server';

const { env } = vi.hoisted(() => ({ env: {} as Record<string, string | undefined> }));
vi.mock('$env/dynamic/private', () => ({ env }));

type CookieCall = { name: string; value: string | null; options: Record<string, unknown> };

let upstream: Server;
let answer: RequestListener;
let cookieCalls: CookieCall[];

beforeEach(async () => {
	cookieCalls = [];
	upstream = createServer((req, res) => answer(req, res));
	await new Promise<void>((resolve) => upstream.listen(0, '127.0.0.1', resolve));
	env.V2X_API_BASE_URL = `http://127.0.0.1:${(upstream.address() as AddressInfo).port}`;
	env.COOKIE_SECURE = undefined;
});

afterEach(() => {
	vi.restoreAllMocks();
	clearAllSessionsForTest();
	upstream.closeAllConnections();
	upstream.close();
});

function reply(status: number, body: unknown): RequestListener {
	return (_req, res) => {
		res.writeHead(status, { 'content-type': 'application/json' });
		res.end(typeof body === 'string' ? body : JSON.stringify(body));
	};
}

/** Runs a handler and returns the status and message a client would get. */
async function call(
	handler: unknown,
	{ method = 'POST', path = '', body, sessionId }: { method?: string; path?: string; body?: unknown; sessionId?: string }
): Promise<{ status: number; body: Record<string, unknown> }> {
	const url = new URL(`http://ui.example/api/broker/${path}`);
	const event = {
		url,
		params: { path },
		request: new Request(url, { method, body: body === undefined ? undefined : JSON.stringify(body) }),
		cookies: {
			get: (name: string) => (name === SESSION_COOKIE ? sessionId : undefined),
			set: (name: string, value: string, options: Record<string, unknown>) =>
				cookieCalls.push({ name, value, options }),
			delete: (name: string, options: Record<string, unknown>) => cookieCalls.push({ name, value: null, options })
		}
	};
	try {
		const response = await (handler as (e: typeof event) => Promise<Response>)(event);
		return { status: response.status, body: await response.json() };
	} catch (e) {
		const failure = e as { status?: number; body?: Record<string, unknown> };
		if (!failure.status || !failure.body) throw e;
		return { status: failure.status, body: failure.body };
	}
}

/** Makes upstream timeouts short and returns the requested durations. */
function shortenTimeouts(): number[] {
	const requested: number[] = [];
	const timeout = AbortSignal.timeout.bind(AbortSignal);
	vi.spyOn(AbortSignal, 'timeout').mockImplementation((ms) => {
		requested.push(ms);
		return timeout(50);
	});
	return requested;
}

const credentials = { username: 'alice', password: 'secret' };

describe('login', () => {
	it('stores the token on the server and sets a Secure, HttpOnly cookie', async () => {
		answer = reply(200, { access_token: 'upstream-token', expires_in: 60 });
		const result = await call(login, { body: credentials });
		expect(result).toEqual({ status: 200, body: { ok: true, username: 'alice' } });
		expect(cookieCalls).toHaveLength(1);
		const [cookie] = cookieCalls;
		expect(cookie.options).toEqual({ path: '/', httpOnly: true, sameSite: 'lax', secure: true, maxAge: 60 });
		expect(getSession(cookie.value ?? '')?.accessToken).toBe('upstream-token');
	});

	it('drops Secure only when COOKIE_SECURE is false', async () => {
		answer = reply(200, { access_token: 'upstream-token' });
		for (const [value, secure] of [['false', false], ['true', true], ['', true]] as const) {
			env.COOKIE_SECURE = value;
			await call(login, { body: credentials });
			expect(cookieCalls.at(-1)?.options.secure).toBe(secure);
		}
	});

	it('answers a wrong password with a fixed message', async () => {
		answer = reply(401, { error: 'invalid_grant', error_description: 'Invalid user credentials' });
		expect(await call(login, { body: credentials })).toEqual({
			status: 401,
			body: { message: 'Invalid username or password' }
		});
		expect(cookieCalls).toEqual([]);
	});

	it.each([
		['an API error', 500, 'Internal server error'],
		['an unavailable API', 503, ''],
		['a wrong Keycloak client secret', 401, { error: 'unauthorized_client' }],
		['a response without a token', 200, {}]
	])('reports %s as 502', async (_name, status, body) => {
		answer = reply(status, body);
		const result = await call(login, { body: credentials });
		expect(result.status).toBe(502);
		expect(result.body.message).toMatch(/^Sign-in is unavailable/);
	});

	it('reports an unreachable API as 502 and a silent one as 504', async () => {
		shortenTimeouts();
		answer = () => {};
		expect((await call(login, { body: credentials })).status).toBe(504);
		upstream.closeAllConnections();
		await new Promise((resolve) => upstream.close(resolve));
		expect((await call(login, { body: credentials })).status).toBe(502);
	});
});

describe('logout', () => {
	it('deletes the session and the cookie', async () => {
		env.COOKIE_SECURE = 'false';
		const { id } = createSession('alice', 'upstream-token', 60);
		expect((await call(logout, { sessionId: id })).status).toBe(200);
		expect(getSession(id)).toBeNull();
		expect(cookieCalls).toMatchObject([{ name: SESSION_COOKIE, value: null, options: { path: '/', secure: false } }]);
	});
});

describe('broker proxy', () => {
	let sessionId: string;
	beforeEach(() => {
		sessionId = createSession('alice', 'upstream-token', 60).id;
	});

	it('requires a session and an allowlisted path', async () => {
		const upstreamCalled = vi.fn();
		answer = upstreamCalled;
		expect((await call(GET, { method: 'GET', path: 'status' })).status).toBe(401);
		expect((await call(GET, { method: 'GET', path: 'secrets', sessionId })).status).toBe(404);
		expect(upstreamCalled).not.toHaveBeenCalled();
	});

	it('forwards the call with the server-side token', async () => {
		answer = (req, res) => reply(200, { url: req.url, authorization: req.headers.authorization })(req, res);
		expect(await call(GET, { method: 'GET', path: 'status', sessionId })).toEqual({
			status: 200,
			body: { url: '/prd/v3/admin/broker/status', authorization: 'Bearer upstream-token' }
		});
	});

	it('ends the session when the API answers 401, and keeps it on other errors', async () => {
		answer = reply(403, {});
		expect((await call(GET, { method: 'GET', path: 'status', sessionId })).status).toBe(403);
		expect(getSession(sessionId)).not.toBeNull();
		expect(cookieCalls).toEqual([]);

		answer = reply(401, {});
		expect((await call(GET, { method: 'GET', path: 'status', sessionId })).status).toBe(401);
		expect(getSession(sessionId)).toBeNull();
		expect(cookieCalls).toMatchObject([{ name: SESSION_COOKIE, value: null, options: { path: '/', secure: true } }]);
	});

	it('answers 504 when the API stalls, and gives a reload more than 30 seconds', async () => {
		const requested = shortenTimeouts();
		answer = () => {};
		expect((await call(GET, { method: 'GET', path: 'status', sessionId })).status).toBe(504);
		// The headers arrive but the body never ends.
		answer = (_req, res) => {
			res.writeHead(200);
			res.write('{');
		};
		expect((await call(POST, { path: 'reload', sessionId })).status).toBe(504);
		expect(requested[0]).toBeLessThan(30_000);
		expect(requested[1]).toBeGreaterThan(30_000);
	});
});
