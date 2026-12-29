<script lang="ts">
  import {
    decodeUtf8,
    describeValue,
    detectEncoding,
    encodeForView,
    hexDump,
    parseEditedValue,
    type ValueEncoding,
  } from '../lib/bytes.js';

  /// slot 值 = 不透明字节。当前值与历史版本值共用这一套查看/编辑界面（#49）：
  /// 文本 / Hex / Base64 三种可编辑视图，只读时额外提供带偏移的 Hex 转储。
  interface Props {
    bytes: Uint8Array | null;
    readonly?: boolean;
    saving?: boolean;
    saveLabel?: string;
    onSave?: (value: string | Uint8Array) => Promise<void> | void;
    onCancel?: () => void;
  }

  let { bytes, readonly = false, saving = false, saveLabel = '保存', onSave, onCancel }: Props = $props();

  type View = ValueEncoding | 'dump';

  let view = $state<View>('text');
  let text = $state('');
  let error = $state<string | null>(null);

  // bytes 引用变化（换了槽位/版本或重新读值）时重置编辑状态。
  $effect(() => {
    const original = bytes;
    const next: View = original && original.length > 0 ? detectEncoding(original) : 'text';
    view = next;
    text = original ? encodeForView(original, next) : '';
    error = null;
  });

  const meta = $derived(describeValue(bytes));
  const isDump = $derived(view === 'dump');
  const dump = $derived(bytes && isDump ? hexDump(bytes) : '');

  function switchView(next: View): void {
    if (next === view) return;
    error = null;
    if (next === 'dump') {
      view = next;
      return;
    }
    let current: Uint8Array;
    if (view === 'dump') {
      current = bytes ?? new Uint8Array();
    } else {
      try {
        const parsed = parseEditedValue(text, view);
        current = typeof parsed === 'string' ? new TextEncoder().encode(parsed) : parsed;
      } catch (cause) {
        // 当前视图内容非法时不静默丢弃：让用户先修正或手动还原。
        error = `${cause instanceof Error ? cause.message : '内容不合法'} 修正后再切换视图，或点「还原」。`;
        return;
      }
    }
    if (next === 'text' && decodeUtf8(current) === null) {
      error = '当前内容不是合法 UTF-8 文本，可继续用 Hex 或 Base64 编辑。';
      return;
    }
    view = next;
    text = encodeForView(current, next);
  }

  function reset(): void {
    error = null;
    const next: View = bytes && bytes.length > 0 ? detectEncoding(bytes) : 'text';
    view = next;
    text = bytes ? encodeForView(bytes, next) : '';
  }

  async function save(): Promise<void> {
    if (!onSave || view === 'dump') return;
    error = null;
    let value: string | Uint8Array;
    try {
      value = parseEditedValue(text, view);
    } catch (cause) {
      error = cause instanceof Error ? cause.message : '内容不合法。';
      return;
    }
    try {
      await onSave(value);
    } catch (cause) {
      error = cause instanceof Error ? cause.message : '保存失败。';
    }
  }
</script>

<div class="value-editor">
  <div class="value-editor__toolbar">
    <div class="row-actions" role="tablist" aria-label="值视图">
      <button class="button--small" class:button--primary={view === 'text'} class:button--ghost={view !== 'text'} type="button" onclick={() => switchView('text')}>文本</button>
      <button class="button--small" class:button--primary={view === 'hex'} class:button--ghost={view !== 'hex'} type="button" onclick={() => switchView('hex')}>Hex</button>
      <button class="button--small" class:button--primary={view === 'base64'} class:button--ghost={view !== 'base64'} type="button" onclick={() => switchView('base64')}>Base64</button>
      {#if readonly}
        <button class="button--small" class:button--primary={view === 'dump'} class:button--ghost={view !== 'dump'} type="button" onclick={() => switchView('dump')}>Hex 转储</button>
      {/if}
    </div>
    <span class="hint">{meta}</span>
  </div>

  {#if error}
    <p class="message message--error" role="alert">{error}</p>
  {/if}

  {#if isDump}
    <pre class="value-editor__dump">{dump}</pre>
  {:else}
    <textarea
      class="value-editor__input"
      class:mono={view !== 'text'}
      rows="10"
      spellcheck="false"
      readonly={readonly}
      aria-label="槽位值"
      bind:value={text}
    ></textarea>
  {/if}

  <p class="hint">
    {#if view === 'text'}
      按 UTF-8 文本读写；包含非法 UTF-8 序列的值请改用 Hex 或 Base64。
    {:else if view === 'hex'}
      两位十六进制一个字节，可用空格/换行/冒号分隔，允许 `0x` 前缀。
    {:else if view === 'base64'}
      标准 Base64（含 `+` `/` 与可选 `=` 填充），保存时还原为原始字节。
    {:else}
      偏移 + 每行 16 字节 + ASCII 栏，只读预览。
    {/if}
  </p>

  {#if !readonly}
    <div class="row-actions">
      <button class="button--primary button--inline" type="button" disabled={saving} onclick={save}>
        {saving ? '保存中…' : saveLabel}
      </button>
      <button class="button--ghost button--inline" type="button" disabled={saving} onclick={reset}>还原</button>
      {#if onCancel}
        <button class="button--ghost button--inline" type="button" disabled={saving} onclick={onCancel}>取消</button>
      {/if}
    </div>
  {/if}
</div>

<style>
  .value-editor {
    display: flex;
    flex-direction: column;
    gap: 0.5rem;
  }
  .value-editor__toolbar {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 0.5rem;
  }
  .value-editor__input,
  .value-editor__dump {
    width: 100%;
    box-sizing: border-box;
  }
  .value-editor__dump {
    max-height: 20rem;
    overflow: auto;
    font-family: var(--font-mono, monospace);
    font-size: 0.8rem;
    white-space: pre;
  }
</style>
