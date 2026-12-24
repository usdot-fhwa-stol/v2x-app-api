import { afterEach, describe, expect, it } from 'vitest';
import {
	brokerBrowserUrl,
	brokerUpstreamUrl,
	counterRate,
	counterRates,
	errorMessage,
	fromLocalInput,
	isAllowedBrokerRequest,
	pushHistory,
	summarizeRejections,
	toLocalInput
} from './brokerApi';

describe('broker URLs', () => {
	it('encodes client ids and query values', () => {
		expect(brokerBrowserUrl(['client'], { clientId: 'a/b c+?#' })).toBe(
			'/api/broker/client?clientId=a%2Fb+c%2B%3F%23'
		);
		expect(isAllowedBrokerRequest('GET', ['client'])).toBe(true);
		expect(isAllowedBrokerRequest('DELETE', ['client'])).toBe(true);
		expect(brokerBrowserUrl(['clients', 'a/b c'], { limit: 5, username: '' })).toBe(
			'/api/broker/clients/a%2Fb%20c?limit=5'
		);
	});

	it('builds the upstream metrics URL', () => {
		expect(brokerUpstreamUrl('http://v2x-app-api:8080/', ['metrics'], '')).toBe(
			'http://v2x-app-api:8080/prd/v3/admin/broker/metrics'
		);
		expect(brokerUpstreamUrl('http://v2x-app-api:8080', ['retained-messages'], '?filter=%23&limit=10')).toBe(
			'http://v2x-app-api:8080/prd/v3/admin/broker/retained-messages?filter=%23&limit=10'
		);
	});
});

describe('counterRate', () => {
	it('returns null for the first sample and for a reset', () => {
		expect(counterRate(undefined, undefined, 10, 5_000)).toBeNull();
		expect(counterRate(10, 0, 5, 5_000)).toBeNull();
		expect(counterRate(10, 5_000, 12, 5_000)).toBeNull();
	});

	it('divides the increase by elapsed seconds', () => {
		expect(counterRate(10, 0, 25, 5_000)).toBe(3);
	});
});

describe('counterRates', () => {
	const name = 'mqtt_broker_j2735_publishes_rejected_total';
	const stale = (value: number) => ({ name, labels: { reason: 'stale' }, value });
	const uptime = (value: number) => ({ name: 'mqtt_broker_uptime_seconds', labels: {}, value });
	const key = `${name}|reason=stale`;

	it('gives no rate for a series that exists at the first poll', () => {
		const first = counterRates(null, [uptime(900), stale(500)], 0);
		expect(first.rates[key]).toBeNull();
		expect(counterRates(first.poll, [uptime(905), stale(510)], 5_000).rates[key]).toBe(2);
	});

	it('counts a series that appears later from zero', () => {
		const first = counterRates(null, [uptime(900)], 0);
		const second = counterRates(first.poll, [uptime(905), stale(5)], 5_000);
		expect(second.rates[key]).toBe(1);
		expect(counterRates(second.poll, [uptime(910), stale(5)], 10_000).rates[key]).toBe(0);
	});

	it('spreads the increase over the time since the last successful poll', () => {
		const first = counterRates(null, [uptime(900)], 0);
		expect(counterRates(first.poll, [uptime(1000), stale(500)], 100_000).rates[key]).toBe(5);
	});

	it('does not count a series twice when one poll leaves it out', () => {
		const first = counterRates(null, [uptime(900), stale(500)], 0);
		const second = counterRates(first.poll, [uptime(905)], 5_000);
		expect(counterRates(second.poll, [uptime(910), stale(510)], 10_000).rates[key]).toBe(1);
	});

	it('starts over after a broker restart', () => {
		const first = counterRates(null, [uptime(900), stale(500)], 0);
		const second = counterRates(first.poll, [uptime(3), stale(800)], 5_000);
		expect(second.restarted).toBe(true);
		expect(second.rates[key]).toBeNull();
		expect(counterRates(second.poll, [uptime(8), stale(810)], 10_000).rates[key]).toBe(2);
	});

	it('counts from zero when a series returns after a restart', () => {
		const first = counterRates(null, [uptime(900), stale(500)], 0);
		const second = counterRates(first.poll, [uptime(3)], 5_000);
		expect(counterRates(second.poll, [uptime(8), stale(5)], 10_000).rates[key]).toBe(1);
	});
});

describe('pushHistory', () => {
	it('drops the series on reset and keeps the last points', () => {
		expect(pushHistory([1, 2], 3, true)).toEqual([3]);
		expect(pushHistory([1, 2, 3], 4, false, 3)).toEqual([2, 3, 4]);
	});
});

describe('errorMessage', () => {
	it('names a forbidden admin call and reads a plain API message', () => {
		expect(errorMessage(403, '')).toBe('This account cannot manage the broker.');
		expect(errorMessage(400, 'bad filter')).toBe('bad filter');
		expect(errorMessage(400, JSON.stringify({ error: 'limit must be a whole number' }))).toBe(
			'limit must be a whole number'
		);
		expect(errorMessage(530, 'error code: 1033')).toMatch(/Cloudflare 1033/);
		expect(errorMessage(502, '<!DOCTYPE html><html>Bad Gateway</html>')).toBe('Upstream error (HTTP 502)');
	});
});

describe('isAllowedBrokerRequest', () => {
	it('allows the admin paths and refuses the rest', () => {
		expect(isAllowedBrokerRequest('GET', ['metrics'])).toBe(true);
		expect(isAllowedBrokerRequest('POST', ['reload'])).toBe(true);
		expect(isAllowedBrokerRequest('GET', ['reload'])).toBe(false);
		expect(isAllowedBrokerRequest('GET', ['denylist'])).toBe(true);
		expect(isAllowedBrokerRequest('POST', ['denylist'])).toBe(true);
		expect(isAllowedBrokerRequest('DELETE', ['denylist', '12'])).toBe(true);
		expect(isAllowedBrokerRequest('DELETE', ['denylist'])).toBe(false);
		expect(isAllowedBrokerRequest('DELETE', ['denylist', 'nope'])).toBe(false);
		expect(isAllowedBrokerRequest('GET', ['denylist', '12'])).toBe(false);
		expect(isAllowedBrokerRequest('DELETE', ['roles', 'vehicle'])).toBe(true);
		for (const removed of ['users', 'trusted-cas']) {
			expect(isAllowedBrokerRequest('GET', [removed])).toBe(false);
			expect(isAllowedBrokerRequest('POST', [removed])).toBe(false);
			expect(isAllowedBrokerRequest('DELETE', [removed, '1'])).toBe(false);
		}
		expect(isAllowedBrokerRequest('DELETE', ['retained-policies', '12'])).toBe(true);
		expect(isAllowedBrokerRequest('DELETE', ['retained-policies', 'nope'])).toBe(false);
		expect(isAllowedBrokerRequest('GET', ['status', '..'])).toBe(false);
		expect(isAllowedBrokerRequest('PUT', ['roles'])).toBe(false);
		expect(isAllowedBrokerRequest('GET', ['clients', 'obu-1'])).toBe(true);
		expect(isAllowedBrokerRequest('GET', ['clients', 'a', 'b'])).toBe(false);
		expect(isAllowedBrokerRequest('GET', ['rejections'])).toBe(true);
		expect(isAllowedBrokerRequest('POST', ['rejections'])).toBe(false);
	});
});

describe('local expiry input', () => {
	const zone = process.env.TZ;
	afterEach(() => {
		if (zone === undefined) delete process.env.TZ;
		else process.env.TZ = zone;
	});

	it.each([
		['America/Denver', '2026-07-01T18:30:00.000Z', '2026-07-01T12:30'],
		['America/Denver', '2026-12-31T18:30:00.000Z', '2026-12-31T11:30'],
		['Asia/Kolkata', '2026-12-31T20:00:00.000Z', '2027-01-01T01:30']
	])('converts between %s local time and an instant', (tz, iso, local) => {
		process.env.TZ = tz;
		expect(toLocalInput(Date.parse(iso))).toBe(local);
		expect(new Date(fromLocalInput(local)).toISOString()).toBe(iso);
	});

	it('never moves an expiry earlier', () => {
		process.env.TZ = 'America/Denver';
		expect(toLocalInput(Date.parse('2026-07-01T18:30:01Z'))).toBe('2026-07-01T12:31');
		// 01:30 occurs twice on this day, at 07:30Z and 08:30Z.
		expect(new Date(fromLocalInput('2026-11-01T01:30')).toISOString()).toBe('2026-11-01T08:30:00.000Z');
	});

	it('refuses an empty value', () => {
		expect(() => fromLocalInput('')).toThrow('valid date');
	});
});

describe('summarizeRejections', () => {
	it('aggregates J2735, non-success auth, ACL, and regional rejection counters', () => {
		const summary = summarizeRejections([
			{ name: 'mqtt_broker_j2735_publishes_rejected_total', labels: { message_type: 'BSM', reason: 'stale' }, value: 4 },
			{ name: 'mqtt_broker_j2735_publishes_rejected_total', labels: { message_type: 'SPAT', reason: 'invalid' }, value: 1 },
			{ name: 'mqtt_broker_auth_attempts_total', labels: { method: 'jwt', result: 'success' }, value: 20 },
			{ name: 'mqtt_broker_auth_attempts_total', labels: { method: 'jwt', result: 'jwt_expired' }, value: 3 },
			{ name: 'mqtt_broker_acl_denied_total', labels: { action: 'publish' }, value: 2 },
			{ name: 'mqtt_broker_regional_publishes_rejected_total', labels: {}, value: 5 }
		]);
		expect(summary.total).toBe(15);
		expect(summary.j2735).toEqual({
			total: 5,
			breakdown: [
				{ label: 'BSM (stale)', value: 4 },
				{ label: 'SPAT (invalid)', value: 1 }
			]
		});
		expect(summary.auth).toEqual({
			total: 3,
			breakdown: [{ label: 'jwt: jwt_expired', value: 3 }]
		});
		expect(summary.acl).toEqual({
			total: 2,
			breakdown: [{ label: 'publish', value: 2 }]
		});
		expect(summary.regional).toEqual({ total: 5 });
	});
});
