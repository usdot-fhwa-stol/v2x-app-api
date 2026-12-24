/** Same-origin browser proxy prefix for V2X-MB admin calls. */
export const BROKER_BROWSER_PREFIX = '/api/broker';

/** Upstream admin prefix on v2x-app-api. */
export const BROKER_UPSTREAM_PREFIX = '/prd/v3/admin/broker';

export const BROKER_POLL_MS = 5000;
export const BROKER_HISTORY_POINTS = 180;

export type AclAction = 'PUBLISH' | 'SUBSCRIBE' | 'ALL';
export type AclPermission = 'ALLOW' | 'DENY';

export type AclRule = {
	topicFilter: string;
	action: AclAction;
	permission: AclPermission;
};

export type BrokerRole = {
	name: string;
	description: string | null;
	rules: AclRule[];
	createdAt: string | null;
	updatedAt: string | null;
	createdBy: string | null;
	updatedBy: string | null;
};

export type BrokerDeniedSubject = {
	id: number;
	subject: string;
	expiresAt: string;
	description: string | null;
	createdAt: string | null;
	updatedAt: string | null;
	createdBy: string | null;
	updatedBy: string | null;
};

export type BrokerRetainedPolicy = {
	id: number;
	topicFilter: string;
	ttlSeconds: number;
	description: string | null;
	createdAt: string | null;
	updatedAt: string | null;
	createdBy: string | null;
	updatedBy: string | null;
};

export type BrokerStatus = {
	version: string;
	startedAt: string | null;
	uptimeSeconds: number;
	clientsConnected: number;
	clientsDisconnected: number;
	clientsMaximum: number;
	subscriptions: number;
	retainedMessages: number;
	retainedMessagesWithExpiry: number;
	inflightMessages: number;
	messagesReceived: number;
	messagesSent: number;
	messagesDropped: number;
	bytesReceived: number;
	bytesSent: number;
	configVersion: number;
	configLoadedAt: string | null;
	listeners: string[];
};

export type BrokerSubscription = { filter: string; qos: number };

export type BrokerClient = {
	clientId: string;
	username: string | null;
	/** Token subject. Absent for an anonymous client. */
	subject?: string | null;
	authMethod: 'jwt' | 'anonymous' | null;
	/** When the broker disconnects the client. Absent for an anonymous client. */
	tokenExpiresAt?: string | null;
	connected: boolean;
	connectedAt: string | null;
	disconnectedAt: string | null;
	remoteAddress: string | null;
	listener: string | null;
	protocolVersion: number;
	cleanSession: boolean;
	subscriptionCount: number;
	inflightMessages: number;
	messagesReceived: number;
	messagesSent: number;
	bytesReceived: number;
	bytesSent: number;
	messagesDropped: number;
	subscriptions?: BrokerSubscription[] | null;
};

export type BrokerClientList = {
	clients: BrokerClient[];
	total: number;
	truncated: boolean;
};

export type BrokerRejection = {
	clientId: string;
	username: string | null;
	remoteAddress: string | null;
	listener: string | null;
	protocolVersion: number;
	topic: string;
	messageType: string;
	reason: string;
	error: string;
	rejectedAt: string;
};

export type BrokerRejectionList = {
	rejections: BrokerRejection[];
	total: number;
	truncated: boolean;
};

export type RejectionBreakdown = {
	label: string;
	value: number;
};

export type RejectionSummary = {
	total: number;
	j2735: { total: number; breakdown: RejectionBreakdown[] };
	auth: { total: number; breakdown: RejectionBreakdown[] };
	acl: { total: number; breakdown: RejectionBreakdown[] };
	regional: { total: number };
};

export type BrokerRetainedMessage = {
	topic: string;
	payloadSize: number;
	qos: number;
	publishedAt: string | null;
	expiresAt: string | null;
	payloadBase64: string | null;
};

export type BrokerRetainedMessageList = {
	messages: BrokerRetainedMessage[];
	total: number;
	truncated: boolean;
};

export type BrokerMetricSample = {
	name: string;
	labels: Record<string, string>;
	value: number;
};

export type BrokerMetrics = { samples: BrokerMetricSample[] };

export type BrokerReloadResult = { configVersion: number };

export type BrokerFetch = <T>(input: string, init?: RequestInit) => Promise<T>;

export const METRIC_HELP: Record<string, string> = {
	mqtt_broker_auth_attempts_total: 'Authentication attempts by method and result.',
	mqtt_broker_acl_denied_total: 'Publishes and deliveries refused by ACL rules.',
	mqtt_broker_retained_expired_total: 'Retained messages deleted by a policy.',
	mqtt_broker_config_reloads_total: 'Configuration reloads by result.',
	mqtt_broker_wide_area_publishes_total: 'Regional wide-area publishes routed to cells in their area.',
	mqtt_broker_wide_area_subscribers_added_total:
		'Subscribers added because they subscribe to a cell inside the area.',
	mqtt_broker_regional_publishes_rejected_total:
		'Regional publishes refused because the geohash levels were invalid.',
	mqtt_broker_j2735_publishes_rejected_total:
		'J2735 publishes rejected because the frame was stale or invalid.',
	mqtt_broker_wide_area_retained_total: 'Retained wide-area messages sent to a new subscription, or skipped.',
	mqtt_broker_packets_received_total: 'Packets received.',
	mqtt_broker_packets_sent_total: 'Packets sent.',
	mqtt_broker_inflight_dropped_total: 'In-flight messages dropped.',
	mqtt_broker_listener_bytes_received_total: 'Bytes received on a listener.',
	mqtt_broker_listener_bytes_sent_total: 'Bytes sent on a listener.',
	mqtt_broker_listener_publishes_received_total: 'PUBLISH packets received on a listener.',
	mqtt_broker_listener_publishes_sent_total: 'PUBLISH packets sent on a listener.',
	mqtt_broker_disconnects_total: 'Client disconnects by reason.'
};

const METRIC_ORDER = Object.keys(METRIC_HELP);

export function brokerBrowserUrl(
	segments: string[],
	query?: Record<string, string | number | boolean | undefined | null>
): string {
	const path = segments.map((segment) => encodeURIComponent(segment)).join('/');
	const params = new URLSearchParams();
	if (query) {
		for (const [key, value] of Object.entries(query)) {
			if (value === undefined || value === null || value === '') continue;
			params.set(key, String(value));
		}
	}
	const search = params.toString();
	const suffix = search ? `?${search}` : '';
	return `${BROKER_BROWSER_PREFIX}/${path}${suffix}`;
}

export function brokerUpstreamUrl(baseUrl: string, segments: string[], search: string): string {
	const path = segments.map((segment) => encodeURIComponent(segment)).join('/');
	let base = baseUrl;
	while (base.endsWith('/')) {
		base = base.slice(0, -1);
	}
	let query = '';
	if (search) {
		query = search.startsWith('?') ? search : `?${search}`;
	}
	return `${base}${BROKER_UPSTREAM_PREFIX}/${path}${query}`;
}

/** Rate of a cumulative counter. Null on the first sample, a non-positive gap, or a reset. */
export function counterRate(
	previous: number | undefined,
	previousAt: number | undefined,
	value: number,
	at: number
): number | null {
	if (previous === undefined || previousAt === undefined) return null;
	const seconds = (at - previousAt) / 1000;
	if (seconds <= 0) return null;
	if (value < previous) return null;
	return (value - previous) / seconds;
}

/** The last successful metrics poll, with the last value seen for each counter. */
export type CounterPoll = { at: number; values: Record<string, { value: number; at: number }> };

export function seriesKey(sample: BrokerMetricSample): string {
	return `${sample.name}|${labelKey(sample.labels)}`;
}

/**
 * Rates of the `_total` samples since the previous poll. A labelled counter does not
 * exist until its first increment, so one that appears after the first poll counts
 * from zero. The first poll and the first one after a broker restart give no rates.
 */
export function counterRates(
	previous: CounterPoll | null,
	samples: BrokerMetricSample[],
	at: number
): { poll: CounterPoll; rates: Record<string, number | null>; restarted: boolean } {
	const counters = samples.filter(
		(sample) => sample.name.endsWith('_total') || sample.name === 'mqtt_broker_uptime_seconds'
	);
	const known = previous?.values ?? {};
	const restarted = counters.some((sample) => sample.value < known[seriesKey(sample)]?.value);
	const values = restarted ? {} : { ...known };
	const rates: Record<string, number | null> = {};
	for (const sample of counters) {
		const key = seriesKey(sample);
		const prior = known[key] ?? { value: 0, at: previous?.at };
		rates[key] = restarted ? null : counterRate(prior.value, prior.at, sample.value, at);
		values[key] = { value: sample.value, at };
	}
	return { poll: { at, values }, rates, restarted };
}

export function pushHistory(points: number[], value: number, reset: boolean, limit = BROKER_HISTORY_POINTS): number[] {
	const base = reset ? [] : points;
	const next = base.concat(value);
	return next.length > limit ? next.slice(next.length - limit) : next;
}

function extractJsonErrorMessage(trimmed: string): string | null {
	try {
		const body = JSON.parse(trimmed) as unknown;
		if (typeof body === 'string' && body.trim()) return body;
		if (!body || typeof body !== 'object') return null;
		const record = body as Record<string, unknown>;
		for (const field of ['error', 'message', 'description'] as const) {
			const val = record[field];
			if (typeof val === 'string' && val.trim()) return val;
		}
	} catch {
		// Plain text from the API, including IllegalArgumentException messages.
	}
	return null;
}

export function errorMessage(status: number, text: string): string {
	if (status === 403) return 'This account cannot manage the broker.';
	const trimmed = text.trim();
	if (!trimmed) return `HTTP ${status}`;
	if (status === 530 || /error code:\s*1033/i.test(trimmed)) {
		return 'Upstream API tunnel is unavailable (Cloudflare 1033). Check v2x-app-api / cloudflared and retry.';
	}
	if (/^<!doctype html|^<html/i.test(trimmed)) {
		return `Upstream error (HTTP ${status})`;
	}
	return extractJsonErrorMessage(trimmed) ?? trimmed;
}

export function labelKey(labels: Record<string, string> | undefined): string {
	if (!labels) return '';
	return Object.keys(labels)
		.sort((a, b) => a.localeCompare(b))
		.map((key) => `${key}=${labels[key]}`)
		.join(', ');
}

export function metricOrder(name: string): number {
	const index = METRIC_ORDER.indexOf(name);
	return index === -1 ? METRIC_ORDER.length : index;
}

/** Extracts client-rejection totals and breakdowns from mqtt_broker_ Prometheus samples. */
export function summarizeRejections(samples: BrokerMetricSample[]): RejectionSummary {
	const j2735: RejectionBreakdown[] = [];
	const auth: RejectionBreakdown[] = [];
	const acl: RejectionBreakdown[] = [];
	let j2735Total = 0;
	let authTotal = 0;
	let aclTotal = 0;
	let regionalTotal = 0;

	for (const sample of samples) {
		const value = Number.isFinite(sample.value) ? sample.value : 0;
		if (sample.name === 'mqtt_broker_j2735_publishes_rejected_total') {
			j2735Total += value;
			const msgType = sample.labels?.message_type || 'unknown';
			const reason = sample.labels?.reason || 'unknown';
			j2735.push({ label: `${msgType} (${reason})`, value });
		} else if (sample.name === 'mqtt_broker_auth_attempts_total') {
			const result = sample.labels?.result ?? '';
			if (result && result !== 'success') {
				authTotal += value;
				const method = sample.labels?.method || 'unknown';
				auth.push({ label: `${method}: ${result}`, value });
			}
		} else if (sample.name === 'mqtt_broker_acl_denied_total') {
			aclTotal += value;
			acl.push({ label: sample.labels?.action || 'unknown', value });
		} else if (sample.name === 'mqtt_broker_regional_publishes_rejected_total') {
			regionalTotal += value;
		}
	}

	const byValueDesc = (a: RejectionBreakdown, b: RejectionBreakdown) =>
		b.value - a.value || a.label.localeCompare(b.label);
	j2735.sort(byValueDesc);
	auth.sort(byValueDesc);
	acl.sort(byValueDesc);

	return {
		total: j2735Total + authTotal + aclTotal + regionalTotal,
		j2735: { total: j2735Total, breakdown: j2735 },
		auth: { total: authTotal, breakdown: auth },
		acl: { total: aclTotal, breakdown: acl },
		regional: { total: regionalTotal }
	};
}

export function formatInstant(value: string | null | undefined): string {
	if (!value) return '—';
	const date = new Date(value);
	if (Number.isNaN(date.getTime())) return value;
	return date.toLocaleString();
}

/** Value for a datetime-local input, in the browser's time zone and rounded up to the minute. */
export function toLocalInput(instant: number): string {
	const minute = Math.ceil(instant / 60_000) * 60_000;
	const offset = new Date(minute).getTimezoneOffset() * 60_000;
	return new Date(minute - offset).toISOString().slice(0, 16);
}

/**
 * The instant of a datetime-local value. When clocks go back, one hour occurs twice;
 * the later one is used so that an expiry is never earlier than intended.
 */
export function fromLocalInput(value: string): number {
	const instant = new Date(value).getTime();
	if (Number.isNaN(instant)) throw new Error('Enter a valid date and time.');
	const later = instant + 3_600_000;
	return toLocalInput(later) === value ? later : instant;
}

export function formatUptime(seconds: number): string {
	const whole = Math.max(0, Math.floor(seconds));
	const hours = Math.floor(whole / 3600);
	const minutes = Math.floor((whole % 3600) / 60);
	const remain = whole % 60;
	if (hours > 0) return `${hours}h ${minutes}m`;
	if (minutes > 0) return `${minutes}m ${remain}s`;
	return `${remain}s`;
}

export function formatCount(value: number): string {
	if (!Number.isFinite(value)) return '—';
	if (Math.abs(value) >= 100) return value.toFixed(0);
	if (Math.abs(value) >= 10) return value.toFixed(1);
	return value.toFixed(2);
}

const TOP_LEVEL = new Set([
	'client',
	'status',
	'metrics',
	'clients',
	'rejections',
	'retained-messages',
	'reload',
	'roles',
	'denylist',
	'retained-policies'
]);

function safeSegment(segment: string): boolean {
	if (!segment || segment === '.' || segment === '..' || segment.length > 1024) return false;
	return !/[\u0000-\u001f\u007f]/.test(segment);
}

function pathKind(segments: string[]): string | null {
	if (segments.length === 0 || segments.some((segment) => !safeSegment(segment))) return null;
	const [head, second] = segments;
	if (segments.length === 1) return TOP_LEVEL.has(head) ? head : null;
	if (segments.length > 2) return null;
	if (head === 'clients') return 'client';
	if (head === 'roles') return 'role';
	if (!/^\d+$/.test(second)) return null;
	if (head === 'retained-policies') return 'policy';
	return head === 'denylist' ? 'denied-subject' : null;
}

const GET_KINDS = new Set([
	'status',
	'metrics',
	'clients',
	'client',
	'rejections',
	'retained-messages',
	'roles',
	'role',
	'denylist',
	'retained-policies'
]);

const POST_KINDS = new Set(['roles', 'denylist', 'retained-policies', 'reload']);

const DELETE_KINDS = new Set(['client', 'retained-messages', 'role', 'policy', 'denied-subject']);

/** True when this method may be forwarded to the broker admin API. */
export function isAllowedBrokerRequest(method: string, segments: string[]): boolean {
	const kind = pathKind(segments);
	if (!kind) return false;
	if (method === 'GET') return GET_KINDS.has(kind);
	if (method === 'POST') return POST_KINDS.has(kind);
	if (method === 'DELETE') return DELETE_KINDS.has(kind);
	return false;
}
