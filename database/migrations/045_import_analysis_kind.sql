ALTER TABLE agent_trigger_settings
  ADD COLUMN import_task_kind ENUM('ANALYZE','COMBINED') NOT NULL DEFAULT 'ANALYZE';
