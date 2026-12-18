<script lang="ts">
	import { onMount } from 'svelte';
	import { brokerBrowserUrl, type BrokerFetch, type BrokerRetainedPolicy } from '$lib/brokerApi';

	let { fetchJson }: { fetchJson: BrokerFetch } = $props();

	let policies = $state<BrokerRetainedPolicy[]>([]);
	let topicFilter = $state('');
	let ttlSeconds = $state(3600);
	let description = $state('');
	let messageText = $state('');
	let busy = $state(false);

	async function load() {
		try {
			policies = await fetchJson<BrokerRetainedPolicy[]>(brokerBrowserUrl(['retained-policies']));
			messageText = '';
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Policy request failed';
		}
	}

	async function save() {
		busy = true;
		try {
			await fetchJson(brokerBrowserUrl(['retained-policies']), {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({
					topicFilter: topicFilter.trim(),
					ttlSeconds: Number(ttlSeconds),
					description: description.trim() || undefined
				})
			});
			messageText = 'Saved policy. The most specific matching filter wins, including messages already stored.';
			topicFilter = '';
			description = '';
			await load();
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Save failed';
		} finally {
			busy = false;
		}
	}

	async function remove(policy: BrokerRetainedPolicy) {
		if (!confirm(`Delete the policy for ${policy.topicFilter}?`)) return;
		busy = true;
		try {
			await fetchJson(brokerBrowserUrl(['retained-policies', String(policy.id)]), { method: 'DELETE' });
			await load();
			messageText = `Deleted policy ${policy.topicFilter}.`;
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Delete failed';
		} finally {
			busy = false;
		}
	}

	onMount(() => {
		void load();
	});
</script>

<section class="space-y-4">
	<p class="text-sm text-gray-600">
		Policies are optional. A policy can shorten the MQTT 5 publish expiry.
		Leave jpo-mec-deposit topics without a policy to use the publisher's interval.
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
		<label class="text-sm">
			Topic filter
			<input class="mt-1 block w-full rounded border border-gray-300 px-2 py-1" bind:value={topicFilter} required />
		</label>
		<label class="text-sm">
			TTL seconds
			<input class="mt-1 block w-full rounded border border-gray-300 px-2 py-1" type="number" min="1" bind:value={ttlSeconds} required />
		</label>
		<label class="text-sm">
			Description
			<input class="mt-1 block w-full rounded border border-gray-300 px-2 py-1" bind:value={description} />
		</label>
		<button type="submit" class="w-fit rounded bg-gray-800 px-3 py-2 text-sm text-white" disabled={busy}>Save policy</button>
	</form>
	<ul class="space-y-1 text-sm">
		{#each policies as policy (policy.id)}
			<li class="flex items-center justify-between gap-2 rounded border border-gray-200 bg-white px-3 py-2">
				<span><code>{policy.topicFilter}</code> · {policy.ttlSeconds}s · {policy.description ?? ''}</span>
				<button type="button" class="text-red-700" disabled={busy} onclick={() => remove(policy)}>Delete</button>
			</li>
		{/each}
	</ul>
</section>
