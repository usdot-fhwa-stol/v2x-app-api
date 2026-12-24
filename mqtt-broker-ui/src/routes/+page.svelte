<script lang="ts">
	import { onMount, tick } from 'svelte';
	import { errorMessage, type BrokerClient } from '$lib/brokerApi';
	import BrokerStatusPanel from './BrokerStatusPanel.svelte';
	import BrokerClientsPanel from './BrokerClientsPanel.svelte';
	import BrokerRetainedPanel from './BrokerRetainedPanel.svelte';
	import BrokerAccessPanel from './BrokerAccessPanel.svelte';
	import BrokerDenylistPanel from './BrokerDenylistPanel.svelte';
	import BrokerPoliciesPanel from './BrokerPoliciesPanel.svelte';
	import BrokerMetricsPanel from './BrokerMetricsPanel.svelte';

	const tabs = [
		['status', 'Status'],
		['clients', 'Clients'],
		['retained', 'Retained'],
		['access', 'Access'],
		['denylist', 'Denylist'],
		['policies', 'Policies'],
		['metrics', 'Metrics']
	] as const;

	type Tab = (typeof tabs)[number][0];

	let tab = $state<Tab>('status');
	let checkingSession = $state(true);
	let authenticatedUser = $state<string | null>(null);
	let forbidden = $state(false);
	let loginUsername = $state('');
	let loginPassword = $state('');
	let loginError = $state('');
	let signingIn = $state(false);
	let denylistPanel = $state<BrokerDenylistPanel>();
	let requests = new AbortController();

	async function loadSession() {
		const res = await fetch('/api/auth/session', {
			headers: { Accept: 'application/json' },
			credentials: 'same-origin'
		});
		if (!res.ok) throw new Error(errorMessage(res.status, await res.text()));
		const data = (await res.json()) as { authenticated?: boolean; username?: string | null };
		authenticatedUser = data.authenticated ? (data.username ?? 'admin') : null;
	}

	async function checkSession() {
		checkingSession = true;
		try {
			await loadSession();
		} catch {
			authenticatedUser = null;
		} finally {
			checkingSession = false;
		}
	}

	async function signIn(event: SubmitEvent) {
		event.preventDefault();
		signingIn = true;
		loginError = '';
		forbidden = false;
		try {
			const res = await fetch('/api/auth/login', {
				method: 'POST',
				headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
				credentials: 'same-origin',
				body: JSON.stringify({ username: loginUsername.trim(), password: loginPassword })
			});
			const text = await res.text();
			if (!res.ok) {
				throw new Error(errorMessage(res.status, text));
			}
			await loadSession();
			if (!authenticatedUser) {
				throw new Error(
					location.protocol === 'http:'
						? 'The password was accepted, but the browser did not keep the session cookie. Open this page over HTTPS, or set COOKIE_SECURE=false on the UI server (MQTT_BROKER_UI_COOKIE_SECURE in Compose) if you must use plain HTTP.'
						: 'The password was accepted, but the browser did not keep the session cookie. Allow cookies for this site.'
				);
			}
			loginPassword = '';
		} catch (e) {
			loginError = e instanceof Error ? e.message : 'Sign-in failed';
		} finally {
			signingIn = false;
		}
	}

	// Requests of an ended session must not act on the next one.
	function endSession() {
		authenticatedUser = null;
		requests.abort();
		requests = new AbortController();
	}

	async function signOut() {
		await fetch('/api/auth/logout', { method: 'POST', credentials: 'same-origin' }).catch(() => {});
		endSession();
		forbidden = false;
		loginError = '';
	}

	async function fetchJson<T>(input: string, init?: RequestInit): Promise<T> {
		if (!authenticatedUser) throw new Error('Session expired. Please sign in again.');
		const headers = new Headers(init?.headers);
		if (!headers.has('Accept')) headers.set('Accept', 'application/json');
		const res = await fetch(input, { ...init, headers, credentials: 'same-origin', signal: requests.signal });
		const text = await res.text();
		if (res.status === 401) {
			endSession();
			loginError = 'Session expired. Please sign in again.';
			throw new Error(errorMessage(401, text));
		}
		if (res.status === 403) {
			forbidden = true;
			throw new Error(errorMessage(403, text));
		}
		if (!res.ok) throw new Error(errorMessage(res.status, text));
		if (!text.trim()) return { ok: true } as T;
		return JSON.parse(text) as T;
	}

	async function denyClient(client: BrokerClient) {
		tab = 'denylist';
		await tick(); // the form can take focus only once its tab is visible
		denylistPanel?.deny(client);
	}

	onMount(() => {
		void checkSession();
	});
</script>

<svelte:head>
	<title>V2X-MB</title>
</svelte:head>

<div class="h-full overflow-auto bg-gray-50 text-gray-900">
	<div class="mx-auto max-w-6xl space-y-4 p-4">
		<header class="flex flex-wrap items-center justify-between gap-2">
			<div>
				<h1 class="text-2xl font-semibold">V2X Message Broker</h1>
				<p class="text-sm text-gray-600">
					Admin views of clients, roles, denied subjects, retained messages, and broker metrics.
				</p>
			</div>
			{#if authenticatedUser}
				<div class="flex items-center gap-3 text-sm">
					<span class="text-gray-600">Signed in as <strong>{authenticatedUser}</strong></span>
					<button
						type="button"
						class="rounded bg-white px-3 py-1.5 text-gray-800 ring-1 ring-gray-300 hover:bg-gray-100"
						onclick={signOut}
					>
						Sign out
					</button>
				</div>
			{/if}
		</header>

		{#if checkingSession}
			<p class="text-sm text-gray-600">Checking session…</p>
		{:else if !authenticatedUser}
			<form class="max-w-sm space-y-3 rounded border border-gray-200 bg-white p-4 shadow-sm" onsubmit={signIn}>
				<h2 class="text-base font-medium">Administrator sign-in</h2>
				{#if loginError}
					<p class="rounded border border-red-200 bg-red-50 p-2 text-sm text-red-800" role="alert">
						{loginError}
					</p>
				{/if}
				<div>
					<label class="block text-sm font-medium text-gray-700" for="broker-username">Username</label>
					<input
						id="broker-username"
						type="text"
						autocomplete="username"
						required
						bind:value={loginUsername}
						class="mt-1 block w-full rounded border-gray-300 text-sm"
					/>
				</div>
				<div>
					<label class="block text-sm font-medium text-gray-700" for="broker-password">Password</label>
					<input
						id="broker-password"
						type="password"
						autocomplete="current-password"
						required
						bind:value={loginPassword}
						class="mt-1 block w-full rounded border-gray-300 text-sm"
					/>
				</div>
				<button
					type="submit"
					disabled={signingIn}
					class="rounded bg-gray-800 px-4 py-2 text-sm font-medium text-white hover:bg-gray-700 disabled:opacity-50"
				>
					{signingIn ? 'Signing in…' : 'Sign in'}
				</button>
			</form>
		{:else if forbidden}
			<p class="rounded border border-amber-200 bg-amber-50 p-3 text-sm" role="alert">
				This account cannot manage the broker.
			</p>
		{:else}
			<!-- Signing in again mounts new panels, so they never show or save data from before the session expired. -->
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
				<BrokerClientsPanel {fetchJson} onDeny={denyClient} />
			</div>
			<div class:hidden={tab !== 'retained'}>
				<BrokerRetainedPanel {fetchJson} />
			</div>
			<div class:hidden={tab !== 'access'}>
				<BrokerAccessPanel {fetchJson} />
			</div>
			<div class:hidden={tab !== 'denylist'}>
				<BrokerDenylistPanel bind:this={denylistPanel} {fetchJson} />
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
