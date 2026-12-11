-- 版本值可以存成「对某个 checkpoint 的 zstd delta」（issue #17）。
--
-- - encoding：'full' | 'zstd_delta'
-- - base_version：delta 的参考 checkpoint（版本号）；full 为 NULL
-- - stored_size：实际落库的字节数（full = size；delta = delta 长度），配额按它算
--
-- 存量行都是全量：stored_size 回填为 size。
ALTER TABLE slot_version
    ADD COLUMN encoding VARCHAR(16) NOT NULL DEFAULT 'full',
    ADD COLUMN base_version BIGINT NULL,
    ADD COLUMN stored_size BIGINT NOT NULL DEFAULT 0;

UPDATE slot_version SET stored_size = size WHERE stored_size = 0;
