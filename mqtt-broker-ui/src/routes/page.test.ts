import { flushSync, mount, unmount } from 'svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { BROKER_POLL_MS, toLocalInput } from '$lib/brokerApi';
import Page from './+page.svelte';

type Handler = (url: URL, init?: RequestInit) => unknown;
type Call = { method: string; path: string; body: Record<string, unknown> | null };

const status = { uptimeSeconds: 1, listeners: [], clientsConnected: 0 };
const role = { name: 'vehicle', description: null, rules: [{ topicFilter: 'a/#', action: 'ALL', permission: 'ALLOW' }] };
const client = (clientId: string) => ({ clientId, connected: true, protocolVersion: 5, subscriptionCount: 0 });

let routes: Record<string, Handler>;
let calls: Call[];
let page: Record<string, unknown>;

beforeEach(() => {
	vi.useFakeTimers();
	calls = [];
	routes = {
		'GET /api/auth/session': () => ({ authenticated: true, username: 'admin' }),
		'POST /api/auth/login': () => ({ ok: true }),
		'GET /api/broker/status': () => status,
		'GET /api/broker/metrics': () => ({ samples: [{ name: 'mqtt_broker_uptime_seconds', labels: {}, value: 1 }] }),
		'GET /api/broker/clients': () => ({ clients: [], total: 0, truncated: false }),
		'GET /api/broker/rejections': () => ({ rejections: [], total: 0, truncated: false }),
		'GET /api/broker/retained-messages': () => ({ messages: [], total: 0, truncated: false }),
		'GET /api/broker/roles': () => [role],
		'GET /api/broker/denylist': () => [],
		'GET /api/broker/retained-policies': () => []
	};
	vi.stubGlobal('confirm', () => true);
	vi.stubGlobal('fetch', async (input: string, init?: RequestInit) => {
		const url = new URL(input, 'http://ui.example');
		const method = init?.method ?? 'GET';
		calls.push({ method, path: url.pathname, body: init?.body ? JSON.parse(String(init.body)) : null });
		const result = await (routes[`${method} ${url.pathname}`] ?? (() => ({ ok: true })))(url, init);
		init?.signal?.throwIfAborted();
		return result instanceof Response ? result : Response.json(result);
	});
});

afterEach(async () => {
	await unmount(page);
	vi.unstubAllGlobals();
	vi.useRealTimers();
});

async function settle(ms = 0) {
	await vi.advanceTimersByTimeAsync(ms);
	flushSync();
}

async function open() {
	page = mount(Page, { target: document.body });
	await settle();
}

function text(): string {
	return document.body.textContent ?? '';
}

function button(label: string): HTMLButtonElement {
	const found = [...document.querySelectorAll('button')].find((item) => item.textContent?.trim().startsWith(label));
	if (!found) throw new Error(`No button ${label}`);
	return found;
}

function field(form: HTMLFormElement, label: string): HTMLInputElement {
	const found = [...form.querySelectorAll('label')].find((item) => item.textContent?.trim().startsWith(label));
	const input = found?.control ?? found?.querySelector('input');
	if (!(input instanceof HTMLInputElement)) throw new Error(`No field ${label}`);
	return input;
}

function type(input: HTMLInputElement, value: string) {
	input.value = value;
	input.dispatchEvent(new Event('input', { bubbles: true }));
	flushSync();
}

async function submit(form: HTMLFormElement) {
	form.dispatchEvent(new SubmitEvent('submit', { bubbles: true, cancelable: true }));
	await settle();
}

const formOf = (label: string) => button(label).form as HTMLFormElement;
const posts = (path: string) => calls.filter((call) => call.method === 'POST' && call.path === path);

async function signIn() {
	const form = formOf('Sign in');
	type(field(form, 'Username'), 'admin');
	type(field(form, 'Password'), 'secret');
	await submit(form);
}

describe('session', () => {
	it('explains a sign-in whose cookie the browser dropped', async () => {
		routes['GET /api/auth/session'] = () => ({ authenticated: false });
		await open();
		await signIn();
		expect(text()).toContain('did not keep the session cookie');
		expect(text()).toContain('COOKIE_SECURE=false');
	});

	it('reloads the lists after signing in again, and drops an edit opened before', async () => {
		await open();
		button('vehicle').click();
		await settle();
		routes['GET /api/broker/status'] = () => new Response('{}', { status: 401 });
		await settle(BROKER_POLL_MS);
		expect(text()).toContain('Session expired');

		const before = calls.length;
		await settle(BROKER_POLL_MS * 2);
		expect(calls.length).toBe(before);

		routes['GET /api/broker/status'] = () => status;
		routes['GET /api/broker/roles'] = () => [{ ...role, rules: [] }];
		await signIn();
		expect(field(formOf('Save role'), 'Name').value).toBe('');
		button('vehicle').click();
		flushSync();
		await submit(formOf('Save role'));
		expect(posts('/api/broker/roles')[0].body).toEqual({ name: 'vehicle', rules: [] });
	});

	it('drops requests that were pending when the session ended', async () => {
		await open();
		type(field(formOf('Save role'), 'Name'), 'rsu');
		let answerRoles = (_: unknown) => {};
		let answerClients = (_: unknown) => {};
		routes['GET /api/broker/roles'] = () => new Promise((resolve) => (answerRoles = resolve));
		routes['GET /api/broker/clients'] = () => new Promise((resolve) => (answerClients = resolve));
		await submit(formOf('Save role')); // looks for an existing role first
		routes['GET /api/broker/status'] = () => new Response('{}', { status: 401 });
		await settle(BROKER_POLL_MS);
		expect(text()).toContain('Session expired');

		const lateRoles = answerRoles;
		const lateClients = answerClients;
		routes['GET /api/broker/status'] = () => status;
		await signIn();
		lateRoles([]);
		lateClients(new Response('{}', { status: 401 }));
		await settle();
		expect(posts('/api/broker/roles')).toEqual([]);
		expect(text()).toContain('Signed in as');
	});

	it('fills every list after signing in again when the first load got a 401', async () => {
		const loaded = { ...routes };
		for (const route of Object.keys(routes)) {
			if (route.startsWith('GET /api/broker/')) routes[route] = () => new Response('{}', { status: 401 });
		}
		await open();
		expect(text()).toContain('Session expired');

		routes = {
			...loaded,
			'GET /api/broker/retained-messages': () => ({ messages: [{ topic: 'retained/topic' }], total: 1, truncated: false }),
			'GET /api/broker/denylist': () => [{ id: 1, subject: 'sub-1', expiresAt: '2026-01-01T00:00:00Z' }],
			'GET /api/broker/retained-policies': () => [{ id: 1, topicFilter: 'policy/#', ttlSeconds: 60 }]
		};
		await signIn();
		for (const item of ['vehicle', 'sub-1', 'retained/topic', 'policy/#']) expect(text()).toContain(item);
		expect([...document.querySelectorAll('[role=status]')].map((item) => item.textContent)).toEqual([]);
	});
});

describe('access panel', () => {
	it('does not overwrite an existing role from the New form', async () => {
		await open();
		type(field(formOf('Save role'), 'Name'), 'vehicle');
		await submit(formOf('Save role'));
		expect(text()).toContain('Role vehicle already exists');
		expect(posts('/api/broker/roles')).toEqual([]);
	});

	it('removes a rule', async () => {
		await open();
		button('vehicle').click();
		flushSync();
		button('Remove').click();
		await submit(formOf('Save role'));
		expect(posts('/api/broker/roles')[0].body).toMatchObject({ name: 'vehicle', rules: [] });
	});
});

describe('denylist panel', () => {
	const now = Date.parse('2026-07-01T12:00:00Z');
	const hour = 3_600_000;
	const instant = (hours: number) => new Date(now + hours * hour).toISOString();
	const denied = { id: 7, subject: 'sub-1', expiresAt: instant(48), description: 'lost OBU', createdBy: 'alice' };
	const jwtClient = { ...client('c1'), username: 'obu-1', authMethod: 'jwt', subject: 'sub-1', tokenExpiresAt: instant(1) };
	const saved = () => posts('/api/broker/denylist').map((call) => call.body);

	beforeEach(() => {
		vi.setSystemTime(now);
		routes['GET /api/broker/clients'] = () => ({ clients: [jwtClient], total: 1, truncated: false });
	});

	it('adds an entry that lasts 24 hours by default, as an ISO instant', async () => {
		await open();
		const form = formOf('New entry');
		type(field(form, 'Subject'), ' sub-2 ');
		await submit(form);
		expect(saved()).toEqual([{ subject: 'sub-2', expiresAt: instant(24) }]);
		expect(text()).toContain('also disable the user in Keycloak');
	});

	it('refuses a past expiry and asks before saving one under an hour', async () => {
		await open();
		const form = formOf('New entry');
		type(field(form, 'Subject'), 'sub-2');
		type(field(form, 'Expires'), toLocalInput(now - hour));
		await submit(form);
		expect(text()).toContain('must be in the future');
		vi.stubGlobal('confirm', () => false);
		type(field(form, 'Expires'), toLocalInput(now + hour / 2));
		await submit(form);
		expect(saved()).toEqual([]);
	});

	it('marks an entry when it expires, and removes it by id', async () => {
		routes['GET /api/broker/denylist'] = () => [{ ...denied, expiresAt: new Date(now + 1000).toISOString() }];
		await open();
		const row = button('Edit').closest('tr') as HTMLTableRowElement;
		expect(row.textContent).toContain('alice');
		expect(row.textContent).not.toContain('expired');
		await settle(BROKER_POLL_MS);
		expect(row.textContent).toContain('expired');
		row.querySelectorAll('button')[1].click();
		await settle();
		expect(calls.some((call) => call.method === 'DELETE' && call.path === '/api/broker/denylist/7')).toBe(true);
	});

	it('does not overwrite an active entry from a new form, but updates it through Edit', async () => {
		routes['GET /api/broker/denylist'] = () => [denied];
		await open();
		const form = formOf('New entry');
		type(field(form, 'Subject'), 'sub-1');
		await submit(form);
		expect(text()).toContain('sub-1 is already denied');
		expect(saved()).toEqual([]);
		button('Edit').click();
		flushSync();
		type(field(form, 'Description'), 'stolen OBU');
		await submit(form);
		expect(saved()).toEqual([{ subject: 'sub-1', expiresAt: instant(48), description: 'stolen OBU' }]);
	});

	it('fills the form from a client and opens the tab', async () => {
		await open();
		expect(text()).toContain('reconnect at once');
		button('Deny subject').click();
		await settle();
		const form = formOf('New entry');
		expect(document.querySelector('[role=tab][aria-selected=true]')?.textContent?.trim()).toBe('Denylist');
		expect(document.activeElement).toBe(field(form, 'Expires'));
		await submit(form);
		expect(saved()).toEqual([{ subject: 'sub-1', expiresAt: instant(24), description: 'User obu-1' }]);
	});

	it('never shortens an existing entry when denying from a client', async () => {
		routes['GET /api/broker/denylist'] = () => [denied];
		await open();
		button('Deny subject').click();
		await settle();
		await submit(formOf('New entry'));
		expect(saved()).toEqual([{ subject: 'sub-1', expiresAt: instant(48), description: 'lost OBU' }]);
	});

	it('offers no deny action for an anonymous client', async () => {
		routes['GET /api/broker/clients'] = () => ({
			clients: [{ ...client('anon'), authMethod: 'anonymous' }],
			total: 1,
			truncated: false
		});
		await open();
		const row = button('Disconnect').closest('tr');
		expect(row?.textContent).toContain('anonymous');
		expect(row?.textContent).not.toContain('Deny subject');
	});
});

describe('polling', () => {
	it('keeps action messages', async () => {
		routes['POST /api/broker/reload'] = () => ({ configVersion: 7 });
		routes['GET /api/broker/clients'] = () => ({ clients: [client('c1')], total: 1, truncated: false });
		routes['DELETE /api/broker/client'] = () => new Response('Disconnect refused', { status: 502 });
		await open();
		button('Reload configuration').click();
		button('Disconnect').click();
		await settle(BROKER_POLL_MS * 2);
		expect(text()).toContain('Config version 7.');
		expect(text()).toContain('Disconnect refused');
	});

	it('does not poll again while a request is pending', async () => {
		const pending = () => new Promise(() => {});
		routes['GET /api/broker/metrics'] = pending;
		routes['GET /api/broker/clients'] = pending;
		await open();
		await settle(BROKER_POLL_MS * 3);
		expect(calls.filter((call) => call.path === '/api/broker/metrics')).toHaveLength(1);
		expect(calls.filter((call) => call.path === '/api/broker/clients')).toHaveLength(1);
	});

	it('ignores an unfiltered client list that arrives after a filtered one', async () => {
		let answerPoll = (_: unknown) => {};
		routes['GET /api/broker/clients'] = (url) =>
			url.searchParams.has('username')
				? { clients: [client('filtered')], total: 1, truncated: false }
				: new Promise((resolve) => (answerPoll = resolve));
		await open();
		const form = [...document.querySelectorAll('form')].find((item) => item.textContent?.includes('Refresh')) as HTMLFormElement;
		type(field(form, 'Username'), 'obu-1');
		await submit(form);
		answerPoll({ clients: [client('unfiltered')], total: 1, truncated: false });
		await settle();
		expect(text()).toContain('filtered');
		expect(text()).not.toContain('unfiltered');
	});
});
