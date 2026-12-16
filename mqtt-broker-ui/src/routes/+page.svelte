<script lang="ts">
	import { onMount } from 'svelte';
	import { BROKER_BROWSER_TOKEN_PATH, parseTokenResponse, tokenRefreshDelayMs } from '$lib/auth';
	import { errorMessage } from '$lib/brokerApi';
	import BrokerStatusPanel from './BrokerStatusPanel.svelte';
	import BrokerClientsPanel from './BrokerClientsPanel.svelte';
	import BrokerRetainedPanel from './BrokerRetainedPanel.svelte';
	import BrokerAccessPanel from './BrokerAccessPanel.svelte';
	import BrokerPoliciesPanel from './BrokerPoliciesPanel.svelte';
	import BrokerMetricsPanel from './BrokerMetricsPanel.svelte';

	const tabs = [
		['status', 'Status'],
		['clients', 'Clients'],
		['retained', 'Retained'],
		['access', 'Access'],
		['policies', 'Policies'],
		['metrics', 'Metrics']
	] as const;

	type Tab = (typeof tabs)[number][0];

	let tab = $state<Tab>('status');
	let token = $state<string | null>(null);
	let forbidden = $state(false);
	let connectError = $state('');
	let connecting = $state(false);
	let refreshTimer: ReturnType<typeof setTimeout> | null = null;
	let tokenRequest: Promise<string> | null = null;

	function clearRefreshTimer() {
		if (refreshTimer) {
			clearTimeout(refreshTimer);
			refreshTimer = null;
		}
	}

	async function fetchAccessToken(): Promise<string> {
		if (tokenRequest) return tokenRequest;
		tokenRequest = (async () => {
			const res = await fetch(BROKER_BROWSER_TOKEN_PATH, {
				method: 'POST',
				headers: { Accept: 'application/json' }
			});
			if (!res.ok) throw new Error(await res.text());
			const parsed = parseTokenResponse(await res.json());
			token = parsed.accessToken;
			clearRefreshTimer();
			refreshTimer = setTimeout(() => {
				void fetchAccessToken().catch((e: unknown) => {
					token = null;
					connectError = e instanceof Error ? e.message : 'Session refresh failed';
				});
			}, tokenRefreshDelayMs(parsed.expiresInSeconds));
			return parsed.accessToken;
		})();
		try {
			return await tokenRequest;
		} finally {
			tokenRequest = null;
		}
	}

	async function connect() {
		connecting = true;
		connectError = '';
		forbidden = false;
		try {
			await fetchAccessToken();
		} catch (e) {
			token = null;
			clearRefreshTimer();
			connectError = e instanceof Error ? e.message : 'Connection failed';
		} finally {
			connecting = false;
		}
	}

	async function fetchJson<T>(input: string, init?: RequestInit): Promise<T> {
		const accessToken = token ?? (await fetchAccessToken());
		const headers = new Headers(init?.headers);
		headers.set('Authorization', `Bearer ${accessToken}`);
		if (!headers.has('Accept')) headers.set('Accept', 'application/json');
		let res = await fetch(input, { ...init, headers });
		if (res.status === 401) {
			const refreshed = await fetchAccessToken();
			headers.set('Authorization', `Bearer ${refreshed}`);
			res = await fetch(input, { ...init, headers });
		}
		const text = await res.text();
		if (res.status === 403) {
			forbidden = true;
			throw new Error(errorMessage(403, text));
		}
		if (!res.ok) throw new Error(errorMessage(res.status, text));
		if (!text.trim()) return { ok: true } as T;
		return JSON.parse(text) as T;
	}

	onMount(() => {
		void connect();
		return () => clearRefreshTimer();
	});
</script>

<svelte:head>
	<title>V2X-MB</title>
</svelte:head>

<div class="h-full overflow-auto bg-gray-50 text-gray-900">
	<div class="mx-auto max-w-6xl space-y-4 p-4">
		<header>
			<h1 class="text-2xl font-semibold">V2X Message Broker</h1>
			<p class="text-sm text-gray-600">
				Admin views of roles, users, clients, retained messages, and broker metrics.
			</p>
		</header>

		{#if connectError}
			<p class="rounded border border-red-200 bg-red-50 p-3 text-sm" role="alert">
				{connectError}
				<button type="button" class="ml-2 underline" onclick={() => connect()}>Retry</button>
			</p>
		{:else if connecting || !token}
			<p class="text-sm text-gray-600">Connecting…</p>
		{:else if forbidden}
			<p class="rounded border border-amber-200 bg-amber-50 p-3 text-sm" role="alert">
				This account cannot manage the broker.
			</p>
		{:else}
			<div class="flex flex-wrap gap-2" role="tablist" aria-label="Broker">
				{#each tabs as [id, label] (id)}
					<button
						type="button"
						role="tab"
						aria-selected={tab === id}
						class="rounded px-3 py-2 text-sm {tab === id ? 'bg-gray-800 text-white' : 'bg-white text-gray-800 ring-1 ring-gray-200'}"
						onclick={() => (tab = id)}
					>
						{label}
					</button>
				{/each}
			</div>

			<div class:hidden={tab !== 'status'}>
				<BrokerStatusPanel {fetchJson} />
			</div>
			<div class:hidden={tab !== 'clients'}>
				<BrokerClientsPanel {fetchJson} />
			</div>
			<div class:hidden={tab !== 'retained'}>
				<BrokerRetainedPanel {fetchJson} />
			</div>
			<div class:hidden={tab !== 'access'}>
				<BrokerAccessPanel {fetchJson} />
			</div>
			<div class:hidden={tab !== 'policies'}>
				<BrokerPoliciesPanel {fetchJson} />
			</div>
			<div class:hidden={tab !== 'metrics'}>
				<BrokerMetricsPanel {fetchJson} />
			</div>
		{/if}
	</div>
</div>
