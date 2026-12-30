<script lang="ts">
  import AuthView from './views/AuthView.svelte';
  import ConsentView from './views/ConsentView.svelte';
  import DashboardView from './views/DashboardView.svelte';
  import DeviceView from './views/DeviceView.svelte';
  import ForgotPasswordView from './views/ForgotPasswordView.svelte';
  import PolicyView from './views/PolicyView.svelte';
  import ResetPasswordView from './views/ResetPasswordView.svelte';
  import VerifyEmailChangeView from './views/VerifyEmailChangeView.svelte';
  import VerifyEmailView from './views/VerifyEmailView.svelte';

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
{:else if path === '/dashboard'}
  <DashboardView />
{:else if path === '/policy'}
  <PolicyView />
{:else if path === '/device'}
  <DeviceView />
{:else if path === '/forgot-password'}
  <ForgotPasswordView />
{:else if path === '/reset-password'}
  <ResetPasswordView />
{:else if path === '/verify-email'}
  <VerifyEmailView />
{:else if path === '/verify-email-change'}
  <VerifyEmailChangeView />
{:else}
  <AuthView mode={path === '/register' ? 'register' : 'login'} />
{/if}
