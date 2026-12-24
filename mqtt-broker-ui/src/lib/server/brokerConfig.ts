import { env } from '$env/dynamic/private';
import { error } from '@sveltejs/kit';
import { validateApiBaseUrl } from '$lib/auth';

export type BrokerUiConfig = {
	apiBaseUrl: string;
};

/**
 * Read upstream v2x-app-api settings from private server environment variables.
 * Optional: V2X_API_BASE_URL (defaults to http://v2x-app-api:8080)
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

	return { apiBaseUrl };
}

/**
 * Attributes of the session cookie. It is Secure unless COOKIE_SECURE is 'false',
 * because the Node server cannot tell whether the browser connected over HTTPS.
 */
export function sessionCookieOptions() {
	return {
		path: '/',
		httpOnly: true,
		sameSite: 'lax' as const,
		secure: env.COOKIE_SECURE?.trim().toLowerCase() !== 'false'
	};
}
