<script lang="ts">
	import { onMount } from 'svelte';
	import {
		BROKER_POLL_MS,
		brokerBrowserUrl,
		formatInstant,
		fromLocalInput,
		toLocalInput,
		type BrokerClient,
		type BrokerDeniedSubject,
		type BrokerFetch
	} from '$lib/brokerApi';

	let { fetchJson }: { fetchJson: BrokerFetch } = $props();

	const HOUR_MS = 3_600_000;
	/** Lifetime of the tokens that Keycloak issues for v2x-mb. */
	const TOKEN_LIFETIME_MS = HOUR_MS;
	const timeZone = Intl.DateTimeFormat().resolvedOptions().timeZone;

	let entries = $state<BrokerDeniedSubject[]>([]);
	let messageText = $state('');
	let busy = $state(false);
	let now = $state(Date.now());
	let draft = $state(blankDraft());
	let expiresInput: HTMLInputElement;

	const isExpired = (entry: BrokerDeniedSubject, at: number) => Date.parse(entry.expiresAt) <= at;

	function defaultExpiry() {
		return Date.now() + 24 * HOUR_MS;
	}

	function blankDraft() {
		return { subject: '', expires: toLocalInput(defaultExpiry()), description: '', editing: false };
	}

	async function load() {
		try {
			entries = await fetchJson<BrokerDeniedSubject[]>(brokerBrowserUrl(['denylist']));
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Denylist request failed';
		}
	}

	function edit(entry: BrokerDeniedSubject) {
		draft = {
			subject: entry.subject,
			expires: toLocalInput(isExpired(entry, Date.now()) ? defaultExpiry() : Date.parse(entry.expiresAt)),
			description: entry.description ?? '',
			editing: true
		};
		expiresInput.focus();
	}

	/** Fills the form from a client. An entry that already lasts longer keeps its expiry. */
	export function deny(client: BrokerClient) {
		if (!client.subject) return;
		const existing = entries.find((entry) => entry.subject === client.subject);
		draft = {
			subject: client.subject,
			expires: toLocalInput(Math.max(defaultExpiry(), existing ? Date.parse(existing.expiresAt) : 0)),
			description: existing?.description ?? (client.username ? `User ${client.username}` : ''),
			editing: existing !== undefined
		};
		messageText = '';
		expiresInput.focus();
	}

	async function save() {
		busy = true;
		try {
			const subject = draft.subject.trim();
			const expiresAt = fromLocalInput(draft.expires);
			if (expiresAt <= Date.now()) throw new Error('The expiry must be in the future.');
			if (
				expiresAt < Date.now() + TOKEN_LIFETIME_MS &&
				!confirm('This entry expires in less than 1 hour. A token issued before now may outlive it. Save anyway?')
			) {
				return;
			}
			// The API replaces an existing entry, so a new one must not shorten an active one.
			if (!draft.editing) {
				const current = await fetchJson<BrokerDeniedSubject[]>(brokerBrowserUrl(['denylist']));
				if (current.some((entry) => entry.subject === subject && !isExpired(entry, Date.now()))) {
					entries = current;
					throw new Error(`Subject ${subject} is already denied. Select Edit in the list to change it.`);
				}
			}
			const expiresIso = new Date(expiresAt).toISOString();
			await fetchJson(brokerBrowserUrl(['denylist']), {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({
					subject,
					expiresAt: expiresIso,
					description: draft.description.trim() || undefined
				})
			});
			messageText = `Denied ${subject} until ${formatInstant(expiresIso)}. To stop new tokens, also disable the user in Keycloak.`;
			draft = blankDraft();
			await load();
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Save failed';
		} finally {
			busy = false;
		}
	}

	async function remove(entry: BrokerDeniedSubject) {
		if (!isExpired(entry, Date.now()) && !confirm(`Remove ${entry.subject}? Its unexpired tokens work again.`)) return;
		busy = true;
		try {
			await fetchJson(brokerBrowserUrl(['denylist', String(entry.id)]), { method: 'DELETE' });
			if (draft.editing && draft.subject === entry.subject) draft = blankDraft();
			messageText = `Removed ${entry.subject}.`;
			await load();
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Remove failed';
		} finally {
			busy = false;
		}
	}

	onMount(() => {
		void load();
		const id = setInterval(() => (now = Date.now()), BROKER_POLL_MS);
		return () => clearInterval(id);
	});
</script>

<section class="space-y-4">
	<p class="text-sm text-gray-600">
		The broker disconnects a denied subject and refuses its logins until the entry expires.
	</p>
	<p class="rounded border border-amber-200 bg-amber-50 p-3 text-sm">
		Urgent revocation takes two steps: deny the subject here, which stops tokens already issued,
		<strong>and</strong> disable the user in Keycloak, which stops new ones.
	</p>
	{#if messageText}
		<p class="text-sm" role="status">{messageText}</p>
	{/if}
	<form
		class="grid gap-3 rounded border border-gray-200 bg-white p-3 sm:grid-cols-3"
		onsubmit={(event) => {
			event.preventDefault();
			void save();
		}}
	>
		<div class="text-sm">
			<label for="deny-subject">Subject</label>
			<input
				id="deny-subject"
				class="mt-1 block w-full rounded border border-gray-300 px-2 py-1"
				aria-describedby="deny-subject-help"
				maxlength="255"
				bind:value={draft.subject}
				disabled={draft.editing}
				required
			/>
			<p id="deny-subject-help" class="mt-1 text-xs text-gray-600">
				The token's <code>sub</code>: the user's ID in Keycloak, not the username.
			</p>
		</div>
		<div class="text-sm">
			<label for="deny-expires">Expires</label>
			<input
				id="deny-expires"
				class="mt-1 block w-full rounded border border-gray-300 px-2 py-1"
				type="datetime-local"
				aria-describedby="deny-expires-help"
				bind:this={expiresInput}
				bind:value={draft.expires}
				required
			/>
			<p id="deny-expires-help" class="mt-1 text-xs text-gray-600">
				Your local time ({timeZone}). An entry must last at least as long as the 1-hour token lifetime.
			</p>
		</div>
		<div class="text-sm">
			<label for="deny-description">Description</label>
			<input
				id="deny-description"
				class="mt-1 block w-full rounded border border-gray-300 px-2 py-1"
				maxlength="1024"
				bind:value={draft.description}
			/>
		</div>
		<div class="flex gap-3 sm:col-span-3">
			<button type="submit" class="rounded bg-gray-800 px-3 py-2 text-sm text-white disabled:opacity-50" disabled={busy}>
				{draft.editing ? 'Update entry' : 'Deny subject'}
			</button>
			<button type="button" class="text-sm text-gray-600" onclick={() => (draft = blankDraft())}>New entry</button>
		</div>
	</form>

	{#if entries.length}
		<div class="overflow-x-auto rounded border border-gray-200 bg-white">
			<table class="min-w-full text-left text-sm">
				<thead class="bg-gray-50 text-xs text-gray-500">
					<tr>
						<th class="px-3 py-2">Subject</th>
						<th class="px-3 py-2">Expires</th>
						<th class="px-3 py-2">Description</th>
						<th class="px-3 py-2">Created by</th>
						<th class="px-3 py-2"></th>
					</tr>
				</thead>
				<tbody>
					{#each entries as entry (entry.id)}
						<tr class="border-t border-gray-100">
							<td class="px-3 py-2 font-mono text-xs">{entry.subject}</td>
							<td class="px-3 py-2">
								{formatInstant(entry.expiresAt)}
								{#if isExpired(entry, now)}
									<span class="ml-1 inline-block rounded bg-gray-200 px-2 py-0.5 text-xs font-medium text-gray-700">expired</span>
								{/if}
							</td>
							<td class="px-3 py-2">{entry.description ?? '—'}</td>
							<td class="px-3 py-2">{entry.createdBy ?? '—'}</td>
							<td class="space-x-3 px-3 py-2">
								<button type="button" class="text-sky-800" onclick={() => edit(entry)}>Edit</button>
								<button type="button" class="text-red-700 disabled:opacity-50" disabled={busy} onclick={() => remove(entry)}>
									Remove
								</button>
							</td>
						</tr>
					{/each}
				</tbody>
			</table>
		</div>
	{:else}
		<p class="text-xs text-gray-500">No denied subjects.</p>
	{/if}
</section>
