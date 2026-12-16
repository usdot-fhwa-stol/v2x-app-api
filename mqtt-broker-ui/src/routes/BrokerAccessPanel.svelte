<script lang="ts">
	import { onMount } from 'svelte';
	import {
		brokerBrowserUrl,
		type AclAction,
		type AclPermission,
		type BrokerCertificate,
		type BrokerFetch,
		type BrokerRole,
		type BrokerTrustedCa,
		type BrokerUser
	} from '$lib/brokerApi';

	let { fetchJson }: { fetchJson: BrokerFetch } = $props();

	type DraftRule = {
		key: number;
		topicFilter: string;
		action: AclAction;
		permission: AclPermission;
	};

	let roles = $state<BrokerRole[]>([]);
	let users = $state<BrokerUser[]>([]);
	let cas = $state<BrokerTrustedCa[]>([]);
	let certificates = $state<BrokerCertificate[]>([]);
	let messageText = $state('');
	let busy = $state(false);
	let ruleSeq = 1;

	let roleDraft = $state({
		name: '',
		description: '',
		editing: false,
		rules: [{ key: 1, topicFilter: '', action: 'SUBSCRIBE' as AclAction, permission: 'ALLOW' as AclPermission }]
	});
	let userDraft = $state({
		username: '',
		password: '',
		enabled: true,
		description: '',
		editing: false,
		roleNames: [] as string[]
	});
	let certPem = $state('');
	let certDescription = $state('');
	let caDraft = $state({ name: '', certificatePem: '', enabled: true, description: '', editing: false });

	function blankRule(): DraftRule {
		ruleSeq += 1;
		return { key: ruleSeq, topicFilter: '', action: 'SUBSCRIBE', permission: 'ALLOW' };
	}

	function resetRole() {
		roleDraft = { name: '', description: '', editing: false, rules: [blankRule()] };
	}

	function resetUser() {
		userDraft = { username: '', password: '', enabled: true, description: '', editing: false, roleNames: [] };
		certificates = [];
	}

	async function loadAll() {
		try {
			const [nextRoles, nextUsers, nextCas] = await Promise.all([
				fetchJson<BrokerRole[]>(brokerBrowserUrl(['roles'])),
				fetchJson<BrokerUser[]>(brokerBrowserUrl(['users'])),
				fetchJson<BrokerTrustedCa[]>(brokerBrowserUrl(['trusted-cas']))
			]);
			roles = nextRoles;
			users = nextUsers;
			cas = nextCas;
			messageText = '';
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Access request failed';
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
			await fetchJson(brokerBrowserUrl(['roles']), {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({
					name: roleDraft.name.trim(),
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
			messageText = `Saved role ${roleDraft.name.trim()}. The broker picks this up within a second.`;
			resetRole();
			await loadAll();
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Save failed';
		} finally {
			busy = false;
		}
	}

	async function deleteRole(name: string) {
		if (!confirm(`Delete role ${name}?`)) return;
		busy = true;
		try {
			await fetchJson(brokerBrowserUrl(['roles', name]), { method: 'DELETE' });
			if (roleDraft.name === name) resetRole();
			await loadAll();
			messageText = `Deleted role ${name}.`;
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Delete failed';
		} finally {
			busy = false;
		}
	}

	function editUser(user: BrokerUser) {
		userDraft = {
			username: user.username,
			password: '',
			enabled: user.enabled,
			description: user.description ?? '',
			editing: true,
			roleNames: [...user.roles]
		};
		void loadCertificates(user.username);
	}

	function toggleRole(name: string) {
		userDraft.roleNames = userDraft.roleNames.includes(name)
			? userDraft.roleNames.filter((role) => role !== name)
			: [...userDraft.roleNames, name];
	}

	async function saveUser() {
		busy = true;
		try {
			const body: Record<string, unknown> = {
				username: userDraft.username.trim(),
				enabled: userDraft.enabled,
				description: userDraft.description.trim() || undefined,
				roles: userDraft.roleNames
			};
			if (userDraft.password) body.password = userDraft.password;
			await fetchJson(brokerBrowserUrl(['users']), {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify(body)
			});
			messageText = `Saved user ${userDraft.username.trim()}.`;
			const username = userDraft.username.trim();
			userDraft.password = '';
			userDraft.editing = true;
			await loadAll();
			await loadCertificates(username);
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Save failed';
		} finally {
			busy = false;
		}
	}

	async function deleteUser(username: string) {
		if (!confirm(`Delete broker user ${username}?`)) return;
		busy = true;
		try {
			await fetchJson(brokerBrowserUrl(['users', username]), { method: 'DELETE' });
			if (userDraft.username === username) resetUser();
			await loadAll();
			messageText = `Deleted user ${username}.`;
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Delete failed';
		} finally {
			busy = false;
		}
	}

	async function clearPassword(username: string) {
		if (!confirm(`Remove the password for ${username}? Certificate login can still work.`)) return;
		busy = true;
		try {
			await fetchJson(brokerBrowserUrl(['users', username, 'password']), { method: 'DELETE' });
			await loadAll();
			messageText = `Cleared password for ${username}.`;
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Clear password failed';
		} finally {
			busy = false;
		}
	}

	async function loadCertificates(username: string) {
		certificates = await fetchJson<BrokerCertificate[]>(brokerBrowserUrl(['users', username, 'certificates']));
	}

	async function addCertificate() {
		if (!userDraft.username.trim()) return;
		busy = true;
		try {
			await fetchJson(brokerBrowserUrl(['users', userDraft.username.trim(), 'certificates']), {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({
					certificatePem: certPem,
					description: certDescription.trim() || undefined
				})
			});
			certPem = '';
			certDescription = '';
			await loadCertificates(userDraft.username.trim());
			await loadAll();
			messageText = 'Certificate pinned. A private key in the PEM is rejected.';
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Certificate upload failed';
		} finally {
			busy = false;
		}
	}

	async function deleteCertificate(fingerprint: string) {
		if (!confirm('Remove this client certificate?')) return;
		busy = true;
		try {
			await fetchJson(
				brokerBrowserUrl(['users', userDraft.username.trim(), 'certificates', fingerprint]),
				{ method: 'DELETE' }
			);
			await loadCertificates(userDraft.username.trim());
			await loadAll();
			messageText = 'Certificate removed.';
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Certificate delete failed';
		} finally {
			busy = false;
		}
	}

	async function saveCa() {
		busy = true;
		try {
			await fetchJson(brokerBrowserUrl(['trusted-cas']), {
				method: 'POST',
				headers: { 'Content-Type': 'application/json' },
				body: JSON.stringify({
					name: caDraft.name.trim(),
					certificatePem: caDraft.certificatePem,
					enabled: caDraft.enabled,
					description: caDraft.description.trim() || undefined
				})
			});
			messageText = `Saved CA ${caDraft.name.trim()}.`;
			caDraft = { name: '', certificatePem: '', enabled: true, description: '', editing: false };
			await loadAll();
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'CA save failed';
		} finally {
			busy = false;
		}
	}

	async function deleteCa(name: string) {
		if (!confirm(`Delete trusted CA ${name}?`)) return;
		busy = true;
		try {
			await fetchJson(brokerBrowserUrl(['trusted-cas', name]), { method: 'DELETE' });
			await loadAll();
			messageText = `Deleted CA ${name}.`;
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'CA delete failed';
		} finally {
			busy = false;
		}
	}

	onMount(() => {
		void loadAll();
	});
</script>

<section class="space-y-8">
	{#if messageText}
		<p class="text-sm" role="status">{messageText}</p>
	{/if}

	<div class="grid gap-6 lg:grid-cols-2">
		<div class="space-y-3">
			<h3 class="font-medium">Roles</h3>
			<p class="text-xs text-gray-600">
				A matching DENY wins. Topics with no matching rule are denied. Filters may contain
				{'${username}'} and {'${clientid}'}. Saving replaces the role's rules.
			</p>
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
					<div class="grid gap-2 sm:grid-cols-3">
						<input class="rounded border border-gray-300 px-2 py-1 text-sm" placeholder="topic filter" bind:value={rule.topicFilter} />
						<select class="rounded border border-gray-300 px-2 py-1 text-sm" bind:value={rule.action}>
							<option value="PUBLISH">PUBLISH</option>
							<option value="SUBSCRIBE">SUBSCRIBE</option>
							<option value="ALL">ALL</option>
						</select>
						<select class="rounded border border-gray-300 px-2 py-1 text-sm" bind:value={rule.permission}>
							<option value="ALLOW">ALLOW</option>
							<option value="DENY">DENY</option>
						</select>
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

		<div class="space-y-3">
			<h3 class="font-medium">Users</h3>
			<p class="text-xs text-gray-600">Leave the password blank to keep the current one. The hash is never shown.</p>
			<ul class="space-y-1 text-sm">
				{#each users as user (user.username)}
					<li class="flex items-center justify-between gap-2 rounded border border-gray-200 bg-white px-3 py-2">
						<button type="button" class="text-left" onclick={() => editUser(user)}>
							<span class="font-medium">{user.username}</span>
							<span class="text-gray-500">
								· {user.enabled ? 'enabled' : 'disabled'} · {user.hasPassword ? 'password' : 'no password'} · {user.certificateCount} certs
							</span>
						</button>
						<button type="button" class="text-red-700" disabled={busy} onclick={() => deleteUser(user.username)}>Delete</button>
					</li>
				{/each}
			</ul>
			<form
				class="space-y-2 rounded border border-gray-200 bg-white p-3"
				onsubmit={(event) => {
					event.preventDefault();
					void saveUser();
				}}
			>
				<label class="block text-sm">
					Username
					<input class="mt-1 block w-full rounded border border-gray-300 px-2 py-1" bind:value={userDraft.username} disabled={userDraft.editing} required />
				</label>
				<label class="block text-sm">
					Password
					<input class="mt-1 block w-full rounded border border-gray-300 px-2 py-1" type="password" autocomplete="new-password" bind:value={userDraft.password} />
				</label>
				<label class="flex items-center gap-2 text-sm">
					<input type="checkbox" bind:checked={userDraft.enabled} />
					Enabled
				</label>
				<label class="block text-sm">
					Description
					<input class="mt-1 block w-full rounded border border-gray-300 px-2 py-1" bind:value={userDraft.description} />
				</label>
				<fieldset class="text-sm">
					<legend>Roles</legend>
					<div class="mt-1 flex flex-wrap gap-3">
						{#each roles as role (role.name)}
							<label class="flex items-center gap-1">
								<input type="checkbox" checked={userDraft.roleNames.includes(role.name)} onchange={() => toggleRole(role.name)} />
								{role.name}
							</label>
						{/each}
					</div>
				</fieldset>
				<div class="flex flex-wrap gap-2">
					<button type="submit" class="rounded bg-gray-800 px-3 py-1 text-sm text-white" disabled={busy}>Save user</button>
					<button type="button" class="text-sm text-gray-600" onclick={resetUser}>New user</button>
					{#if userDraft.editing}
						<button type="button" class="text-sm text-red-700" disabled={busy} onclick={() => clearPassword(userDraft.username)}>
							Clear password
						</button>
					{/if}
				</div>
			</form>

			{#if userDraft.editing}
				<div class="space-y-2 rounded border border-gray-200 bg-white p-3">
					<h4 class="text-sm font-medium">Certificates for {userDraft.username}</h4>
					<ul class="space-y-1 text-xs">
						{#each certificates as cert (cert.fingerprintSha256)}
							<li class="flex items-start justify-between gap-2">
								<span>
									<code>{cert.fingerprintSha256}</code>
									<span class="block text-gray-500">{cert.subject ?? cert.description ?? ''}</span>
								</span>
								<button type="button" class="text-red-700" disabled={busy} onclick={() => deleteCertificate(cert.fingerprintSha256)}>
									Remove
								</button>
							</li>
						{/each}
					</ul>
					<label class="block text-sm">
						Certificate PEM
						<textarea class="mt-1 block w-full rounded border border-gray-300 px-2 py-1 font-mono text-xs" rows="4" bind:value={certPem}></textarea>
					</label>
					<label class="block text-sm">
						Description
						<input class="mt-1 block w-full rounded border border-gray-300 px-2 py-1" bind:value={certDescription} />
					</label>
					<button type="button" class="rounded bg-gray-800 px-3 py-1 text-sm text-white" disabled={busy || !certPem.trim()} onclick={() => addCertificate()}>
						Pin certificate
					</button>
				</div>
			{/if}
		</div>
	</div>

	<div class="space-y-3">
		<h3 class="font-medium">Trusted CAs</h3>
		<p class="text-xs text-gray-600">Used when the broker accepts a client certificate whose common name is the username.</p>
		<ul class="space-y-1 text-sm">
			{#each cas as ca (ca.name)}
				<li class="flex items-center justify-between gap-2 rounded border border-gray-200 bg-white px-3 py-2">
					<span>{ca.name} · {ca.enabled ? 'enabled' : 'disabled'} · {ca.subject ?? ''}</span>
					<button type="button" class="text-red-700" disabled={busy} onclick={() => deleteCa(ca.name)}>Delete</button>
				</li>
			{/each}
		</ul>
		<form
			class="grid gap-2 rounded border border-gray-200 bg-white p-3"
			onsubmit={(event) => {
				event.preventDefault();
				void saveCa();
			}}
		>
			<label class="text-sm">
				Name
				<input class="mt-1 block w-full rounded border border-gray-300 px-2 py-1" bind:value={caDraft.name} required />
			</label>
			<label class="text-sm">
				CA PEM
				<textarea class="mt-1 block w-full rounded border border-gray-300 px-2 py-1 font-mono text-xs" rows="4" bind:value={caDraft.certificatePem} required></textarea>
			</label>
			<label class="text-sm">
				Description
				<input class="mt-1 block w-full rounded border border-gray-300 px-2 py-1" bind:value={caDraft.description} />
			</label>
			<label class="flex items-center gap-2 text-sm">
				<input type="checkbox" bind:checked={caDraft.enabled} />
				Enabled
			</label>
			<button type="submit" class="w-fit rounded bg-gray-800 px-3 py-1 text-sm text-white" disabled={busy}>Save CA</button>
		</form>
	</div>
</section>
