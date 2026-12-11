import js from '@eslint/js';
import svelte from 'eslint-plugin-svelte';
import globals from 'globals';
import tseslint from 'typescript-eslint';

export default tseslint.config(
  // `webui/` 是独立的演示应用：自带 package.json / package-lock.json（npm 管理、不在 pnpm
  // workspace 里），也不参与本包的类型检查与构建。它有自己的工程约定，不该被这里的规则
  // 判错（否则 `eslint .` 会把 vendored 代码一起扫进来，CI 的 lint 步骤直接失败）。
  { ignores: ['dist/**', 'node_modules/**', 'webui/**'] },
  js.configs.recommended,
  ...tseslint.configs.recommended,
  ...svelte.configs['flat/recommended'],
  {
    files: ['**/*.svelte', '**/*.svelte.ts'],
    languageOptions: {
      parserOptions: {
        parser: tseslint.parser,
      },
      globals: {
        ...globals.browser,
      },
    },
  },
  {
    files: ['**/*.ts'],
    languageOptions: {
      ecmaVersion: 2022,
      sourceType: 'module',
    },
    rules: {
      'no-undef': 'off',
      '@typescript-eslint/consistent-type-imports': 'error',
      '@typescript-eslint/no-unused-vars': ['error', { argsIgnorePattern: '^_' }],
    },
  },
);
