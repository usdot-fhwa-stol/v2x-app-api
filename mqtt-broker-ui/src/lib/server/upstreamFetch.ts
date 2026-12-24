import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import http from 'node:http';
import https from 'node:https';
import tls from 'node:tls';
import type { IncomingMessage, RequestOptions } from 'node:http';

function normalizePem(pem: string): string {
	return pem.replaceAll('\r\n', '\n').trim() + '\n';
}

function tryReadPem(path: string): string | null {
	try {
		if (!existsSync(path)) return null;
		const text = readFileSync(path, 'utf8');
		if (!text.includes('BEGIN CERTIFICATE')) return null;
		return normalizePem(text);
	} catch {
		return null;
	}
}

function loadExtraCaPems(): string[] {
	const pems: string[] = [];
	const seen = new Set<string>();

	const add = (pem: string | null) => {
		if (!pem || seen.has(pem)) return;
		seen.add(pem);
		pems.push(pem);
	};

	const envPath = process.env.NODE_EXTRA_CA_CERTS?.trim();
	if (envPath) add(tryReadPem(envPath));

	for (const dir of ['/app/certs', join(process.cwd(), 'certs')]) {
		if (!existsSync(dir)) continue;
		try {
			for (const name of readdirSync(dir)) {
				if (!name.endsWith('.pem') && !name.endsWith('.crt')) continue;
				add(tryReadPem(join(dir, name)));
			}
		} catch {
			/* ignore unreadable cert dir */
		}
	}

	return pems;
}

const extraCas = loadExtraCaPems();
const httpsAgent =
	extraCas.length > 0
		? new https.Agent({
				ca: [...tls.rootCertificates, ...extraCas],
				rejectUnauthorized: true,
				allowPartialTrustChain: true
			})
		: undefined;

const NULL_BODY_STATUSES = new Set([101, 103, 204, 205, 304]);
const HOP_BY_HOP_HEADERS = new Set([
	'connection',
	'keep-alive',
	'proxy-authenticate',
	'proxy-authorization',
	'te',
	'trailers',
	'transfer-encoding',
	'upgrade',
	'content-length'
]);

function headersToRecord(headers?: HeadersInit): Record<string, string> {
	if (!headers) return {};
	const result: Record<string, string> = {};
	new Headers(headers).forEach((value, key) => {
		result[key] = value;
	});
	return result;
}

function incomingToResponse(res: IncomingMessage, body: Uint8Array<ArrayBuffer>): Response {
	const status = res.statusCode ?? 500;
	const nullBody = NULL_BODY_STATUSES.has(status);
	const headerInit: Record<string, string> = {};
	for (const [key, value] of Object.entries(res.headers)) {
		if (value === undefined) continue;
		if (nullBody && HOP_BY_HOP_HEADERS.has(key.toLowerCase())) continue;
		headerInit[key] = Array.isArray(value) ? value.join(', ') : value;
	}
	return new Response(nullBody ? null : body, {
		status,
		statusText: res.statusMessage ?? '',
		headers: headerInit
	});
}

function bodyToUint8Array(body: BodyInit | null | undefined): Uint8Array | undefined {
	if (body == null) return undefined;
	if (typeof body === 'string') return new TextEncoder().encode(body);
	if (body instanceof Uint8Array) return body;
	if (body instanceof ArrayBuffer) return new Uint8Array(body);
	throw new Error('upstreamFetch only supports string or binary request bodies');
}

export function upstreamFetch(url: string, init: RequestInit = {}): Promise<Response> {
	const parsed = new URL(url);
	if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
		return Promise.reject(new Error(`Unsupported protocol: ${parsed.protocol}`));
	}

	const isHttps = parsed.protocol === 'https:';
	const method = (init.method ?? 'GET').toUpperCase();
	const headers = headersToRecord(init.headers);
	const body = bodyToUint8Array(init.body);

	if (body && !headers['content-length'] && !headers['Content-Length']) {
		headers['Content-Length'] = String(body.byteLength);
	}

	const options: RequestOptions = {
		method,
		headers,
		signal: init.signal ?? undefined,
		...(isHttps && httpsAgent ? { agent: httpsAgent } : {})
	};

	return new Promise((resolve, reject) => {
		const requestFn = isHttps ? https.request : http.request;
		const req = requestFn(url, options, (res) => {
			const chunks: Uint8Array[] = [];
			res.on('data', (chunk: Uint8Array) => chunks.push(chunk));
			res.on('end', () => {
				const total = chunks.reduce((n, c) => n + c.byteLength, 0);
				const merged = new Uint8Array(total);
				let offset = 0;
				for (const chunk of chunks) {
					merged.set(chunk, offset);
					offset += chunk.byteLength;
				}
				resolve(incomingToResponse(res, merged));
			});
			res.on('error', reject);
		});
		req.on('error', reject);
		if (body) req.write(body);
		req.end();
	});
}
