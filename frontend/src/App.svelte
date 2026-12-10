<script lang="ts">
  import AuthView from './views/AuthView.svelte';
  import ConsentView from './views/ConsentView.svelte';

  function normalizePath(value: string): string {
    const trimmed = value.replace(/\/+$/, '');
    return trimmed.length > 0 ? trimmed : '/';
  }

  const path = normalizePath(window.location.pathname);
</script>

<svelte:head>
  <title>SlotSync</title>
</svelte:head>

{#if path === '/oauth2/consent'}
  <ConsentView />
{:else}
  <AuthView mode={path === '/register' ? 'register' : 'login'} />
{/if}
