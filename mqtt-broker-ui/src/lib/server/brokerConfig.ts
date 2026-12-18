import { env } from '$env/dynamic/private';
import { error } from '@sveltejs/kit';
import { validateApiBaseUrl } from '$lib/auth';

export type BrokerUiConfig = {
	apiBaseUrl: string;
	cookieSecureOverride: boolean | null;
};

/**
 * Read upstream v2x-app-api settings from private server environment variables.
 * Optional: V2X_API_BASE_URL (defaults to http://v2x-app-api:8080)
 * Optional: COOKIE_SECURE ('true' or 'false'; auto-detected from request protocol when unset)
 */
export function getBrokerUiConfig(): BrokerUiConfig {
	let apiBaseUrl: string;
	try {
		apiBaseUrl = validateApiBaseUrl(env.V2X_API_BASE_URL);
	} catch (e) {
		throw error(
			500,
			e instanceof Error
				? `V2X_API_BASE_URL is invalid: ${e.message}`
				: 'V2X_API_BASE_URL is invalid'
		);
	}

	const rawSecure = env.COOKIE_SECURE?.trim().toLowerCase();
	let cookieSecureOverride: boolean | null = null;
	if (rawSecure === 'true') {
		cookieSecureOverride = true;
	} else if (rawSecure === 'false') {
		cookieSecureOverride = false;
	}

	return { apiBaseUrl, cookieSecureOverride };
}

export function shouldUseSecureCookie(url: URL, request: Request): boolean {
	const { cookieSecureOverride } = getBrokerUiConfig();
	if (cookieSecureOverride !== null) return cookieSecureOverride;
	if (url.protocol === 'https:') return true;
	return request.headers.get('x-forwarded-proto')?.split(',')[0]?.trim().toLowerCase() === 'https';
}
