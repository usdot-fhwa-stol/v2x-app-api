<script lang="ts">
	import { onMount } from 'svelte';
	import {
		brokerBrowserUrl,
		formatInstant,
		type BrokerFetch,
		type BrokerRetainedMessage,
		type BrokerRetainedMessageList
	} from '$lib/brokerApi';

	let { fetchJson }: { fetchJson: BrokerFetch } = $props();

	let filter = $state('#');
	let limit = $state(100);
	let list = $state<BrokerRetainedMessageList | null>(null);
	let payload = $state<BrokerRetainedMessage | null>(null);
	let messageText = $state('');
	let busy = $state(false);

	async function load() {
		try {
			list = await fetchJson<BrokerRetainedMessageList>(
				brokerBrowserUrl(['retained-messages'], { filter: filter.trim() || '#', limit, includePayload: false })
			);
			messageText = '';
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Retained request failed';
		}
	}

	async function showPayload(topic: string) {
		try {
			const one = await fetchJson<BrokerRetainedMessageList>(
				brokerBrowserUrl(['retained-messages'], { filter: topic, limit: 1, includePayload: true })
			);
			payload = one.messages[0] ?? null;
			messageText = payload ? '' : 'No retained message on that topic.';
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Payload request failed';
		}
	}

	async function remove(topic: string) {
		if (!confirm(`Delete the retained message on ${topic}?`)) return;
		busy = true;
		try {
			await fetchJson(brokerBrowserUrl(['retained-messages'], { topic }), { method: 'DELETE' });
			if (payload?.topic === topic) payload = null;
			await load();
			messageText = `Deleted ${topic}.`;
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Delete failed';
		} finally {
			busy = false;
		}
	}

	function decodePayload(value: string | null): string {
		if (!value) return '';
		try {
			const bytes = Uint8Array.from(atob(value), (char) => char.charCodeAt(0));
			return new TextDecoder().decode(bytes);
		} catch {
			return value;
		}
	}

	onMount(() => {
		void load();
	});
</script>

<section class="space-y-4">
	<form
		class="flex flex-wrap items-end gap-3"
		onsubmit={(event) => {
			event.preventDefault();
			void load();
		}}
	>
		<label class="text-sm">
			Topic filter
			<input class="mt-1 block w-64 rounded border border-gray-300 px-2 py-1" bind:value={filter} />
		</label>
		<label class="text-sm">
			Limit
			<input
				class="mt-1 block w-24 rounded border border-gray-300 px-2 py-1"
				type="number"
				min="1"
				max="10000"
				bind:value={limit}
			/>
		</label>
		<button type="submit" class="rounded bg-gray-800 px-3 py-2 text-sm text-white">Refresh</button>
	</form>

	{#if messageText}
		<p class="text-sm" role="status">{messageText}</p>
	{/if}

	{#if list}
		<p class="text-xs text-gray-500">
			Showing {list.messages.length} of {list.total}{list.truncated ? ' (truncated)' : ''}.
			Expires shows the earliest deadline set by the publisher or broker.
		</p>
		<div class="overflow-x-auto rounded border border-gray-200 bg-white">
			<table class="min-w-full text-left text-sm">
				<thead class="bg-gray-50 text-xs text-gray-500">
					<tr>
						<th class="px-3 py-2">Topic</th>
						<th class="px-3 py-2">QoS</th>
						<th class="px-3 py-2">Bytes</th>
						<th class="px-3 py-2">Published</th>
						<th class="px-3 py-2">Expires</th>
						<th class="px-3 py-2"></th>
					</tr>
				</thead>
				<tbody>
					{#each list.messages as message (message.topic)}
						<tr class="border-t border-gray-100">
							<td class="px-3 py-2"><code>{message.topic}</code></td>
							<td class="px-3 py-2">{message.qos}</td>
							<td class="px-3 py-2">{message.payloadSize}</td>
							<td class="px-3 py-2">{formatInstant(message.publishedAt)}</td>
							<td class="px-3 py-2">{formatInstant(message.expiresAt)}</td>
							<td class="px-3 py-2 space-x-3">
								<button type="button" class="text-sky-800" onclick={() => showPayload(message.topic)}>Payload</button>
								<button
									type="button"
									class="text-red-700 disabled:opacity-50"
									disabled={busy}
									onclick={() => remove(message.topic)}
								>
									Delete
								</button>
							</td>
						</tr>
					{/each}
				</tbody>
			</table>
		</div>
	{/if}

	{#if payload}
		<div class="rounded border border-gray-200 bg-white p-3 text-sm">
			<h3 class="font-medium">{payload.topic}</h3>
			<pre class="mt-2 max-h-64 overflow-auto whitespace-pre-wrap text-xs">{decodePayload(payload.payloadBase64)}</pre>
		</div>
	{/if}
</section>
