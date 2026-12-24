<script lang="ts">
	import { onMount } from 'svelte';
	import {
		brokerBrowserUrl,
		type AclAction,
		type AclPermission,
		type BrokerFetch,
		type BrokerRole
	} from '$lib/brokerApi';

	let { fetchJson }: { fetchJson: BrokerFetch } = $props();

	type DraftRule = {
		key: number;
		topicFilter: string;
		action: AclAction;
		permission: AclPermission;
	};

	let roles = $state<BrokerRole[]>([]);
	let messageText = $state('');
	let busy = $state(false);
	let ruleSeq = 1;

	let roleDraft = $state({
		name: '',
		description: '',
		editing: false,
		rules: [{ key: 1, topicFilter: '', action: 'SUBSCRIBE' as AclAction, permission: 'ALLOW' as AclPermission }]
	});

	function blankRule(): DraftRule {
		ruleSeq += 1;
		return { key: ruleSeq, topicFilter: '', action: 'SUBSCRIBE', permission: 'ALLOW' };
	}

	function resetRole() {
		roleDraft = { name: '', description: '', editing: false, rules: [blankRule()] };
	}

	async function load() {
		try {
			roles = await fetchJson<BrokerRole[]>(brokerBrowserUrl(['roles']));
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Role request failed';
		}
	}

	function editRole(role: BrokerRole) {
		roleDraft = {
			name: role.name,
			description: role.description ?? '',
			editing: true,
			rules: role.rules.length
				? role.rules.map((rule) => {
						ruleSeq += 1;
						return {
							key: ruleSeq,
							topicFilter: rule.topicFilter,
							action: rule.action,
							permission: rule.permission ?? 'ALLOW'
						};
					})
				: [blankRule()]
		};
	}

	async function saveRole() {
		busy = true;
		try {
			const name = roleDraft.name.trim();
			// The API replaces an existing role, so a new one must not reuse a name.
			if (!roleDraft.editing) {
				const current = await fetchJson<BrokerRole[]>(brokerBrowserUrl(['roles']));
				if (current.some((role) => role.name === name)) {
					throw new Error(`Role ${name} already exists. Select it in the list to edit it.`);
				}
			}
			await fetchJson(brokerBrowserUrl(['roles']), {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({
					name,
					description: roleDraft.description.trim() || undefined,
					rules: roleDraft.rules
						.filter((rule) => rule.topicFilter.trim())
						.map((rule) => ({
							topicFilter: rule.topicFilter.trim(),
							action: rule.action,
							permission: rule.permission
						}))
				})
			});
			messageText = `Saved role ${name}. The broker picks this up within a second.`;
			resetRole();
			await load();
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Save failed';
		} finally {
			busy = false;
		}
	}

	async function deleteRole(name: string) {
		if (!confirm(`Delete role ${name}? Users who still hold it in Keycloak can no longer log in to the broker.`)) return;
		busy = true;
		try {
			await fetchJson(brokerBrowserUrl(['roles', name]), { method: 'DELETE' });
			if (roleDraft.name === name) resetRole();
			await load();
			messageText = `Deleted role ${name}.`;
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
	{#if messageText}
		<p class="text-sm" role="status">{messageText}</p>
	{/if}

	<div class="space-y-2">
		<h3 class="font-medium">Roles</h3>
		<p class="text-sm text-gray-600">
			A role name must match a client role of the <code>v2x-mb</code> client in Keycloak, where users are
			assigned to it. If a user holds a <code>v2x-mb</code> role that is missing here, the broker refuses
			that user's logins.
		</p>
		<p class="text-xs text-gray-600">
			A matching DENY wins. Topics with no matching rule are denied. Filters may contain
			{'${username}'} and {'${clientid}'}. Saving replaces the role's rules.
		</p>
	</div>

	<div class="grid gap-6 lg:grid-cols-2">
		<ul class="space-y-1 text-sm">
			{#each roles as role (role.name)}
				<li class="flex items-center justify-between gap-2 rounded border border-gray-200 bg-white px-3 py-2">
					<button type="button" class="text-left" onclick={() => editRole(role)}>
						<span class="font-medium">{role.name}</span>
						<span class="text-gray-500"> · {role.rules.length} rules</span>
					</button>
					<button type="button" class="text-red-700" disabled={busy} onclick={() => deleteRole(role.name)}>Delete</button>
				</li>
			{/each}
		</ul>
		<form
			class="space-y-2 rounded border border-gray-200 bg-white p-3"
			onsubmit={(event) => {
				event.preventDefault();
				void saveRole();
			}}
		>
			<label class="block text-sm">
				Name
				<input class="mt-1 block w-full rounded border border-gray-300 px-2 py-1" bind:value={roleDraft.name} disabled={roleDraft.editing} required />
			</label>
			<label class="block text-sm">
				Description
				<input class="mt-1 block w-full rounded border border-gray-300 px-2 py-1" bind:value={roleDraft.description} />
			</label>
			{#each roleDraft.rules as rule (rule.key)}
				<div class="grid gap-2 sm:grid-cols-[1fr_1fr_1fr_auto]">
					<input class="rounded border border-gray-300 px-2 py-1 text-sm" aria-label="Topic filter" placeholder="topic filter" bind:value={rule.topicFilter} />
					<select class="rounded border border-gray-300 px-2 py-1 text-sm" aria-label="Action" bind:value={rule.action}>
						<option value="PUBLISH">PUBLISH</option>
						<option value="SUBSCRIBE">SUBSCRIBE</option>
						<option value="ALL">ALL</option>
					</select>
					<select class="rounded border border-gray-300 px-2 py-1 text-sm" aria-label="Permission" bind:value={rule.permission}>
						<option value="ALLOW">ALLOW</option>
						<option value="DENY">DENY</option>
					</select>
					<button
						type="button"
						class="text-sm text-red-700"
						onclick={() => (roleDraft.rules = roleDraft.rules.filter((item) => item.key !== rule.key))}
					>
						Remove
					</button>
				</div>
			{/each}
			<div class="flex gap-2">
				<button type="button" class="text-sm text-sky-800" onclick={() => (roleDraft.rules = [...roleDraft.rules, blankRule()])}>
					Add rule
				</button>
				<button type="button" class="text-sm text-gray-600" onclick={resetRole}>New role</button>
				<button type="submit" class="rounded bg-gray-800 px-3 py-1 text-sm text-white" disabled={busy}>Save role</button>
			</div>
		</form>
	</div>
</section>
