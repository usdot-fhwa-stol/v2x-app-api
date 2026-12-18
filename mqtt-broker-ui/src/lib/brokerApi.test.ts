import { describe, expect, it } from 'vitest';
import {
	brokerBrowserUrl,
	brokerUpstreamUrl,
	counterRate,
	errorMessage,
	isAllowedBrokerRequest,
	pushHistory,
	summarizeRejections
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
		expect(isAllowedBrokerRequest('DELETE', ['users', 'obu-1', 'password'])).toBe(true);
		expect(isAllowedBrokerRequest('POST', ['users', 'obu-1', 'password'])).toBe(false);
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

describe('summarizeRejections', () => {
	it('aggregates J2735, non-success auth, ACL, and regional rejection counters', () => {
		const summary = summarizeRejections([
			{ name: 'mqtt_broker_j2735_publishes_rejected_total', labels: { message_type: 'BSM', reason: 'stale' }, value: 4 },
			{ name: 'mqtt_broker_j2735_publishes_rejected_total', labels: { message_type: 'SPAT', reason: 'invalid' }, value: 1 },
			{ name: 'mqtt_broker_auth_attempts_total', labels: { method: 'password', result: 'success' }, value: 20 },
			{ name: 'mqtt_broker_auth_attempts_total', labels: { method: 'password', result: 'bad_password' }, value: 3 },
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
			breakdown: [{ label: 'password: bad_password', value: 3 }]
		});
		expect(summary.acl).toEqual({
			total: 2,
			breakdown: [{ label: 'publish', value: 2 }]
		});
		expect(summary.regional).toEqual({ total: 5 });
	});
});
