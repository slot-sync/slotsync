ALTER TABLE slot_version ADD COLUMN actor_id VARCHAR(64) NULL;
UPDATE slot_version SET actor_id = user_id WHERE actor_id IS NULL;
ALTER TABLE slot_version MODIFY actor_id VARCHAR(64) NOT NULL;
