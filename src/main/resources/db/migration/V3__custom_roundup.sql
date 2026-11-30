-- Custom round-up schedules: chosen weekdays x one or more times of day.
ALTER TABLE roundup_settings DROP CONSTRAINT IF EXISTS roundup_settings_frequency_check;
ALTER TABLE roundup_settings ADD CONSTRAINT roundup_settings_frequency_check
    CHECK (frequency IN ('hours', 'daily', 'weekly', 'monthly', 'custom'));
ALTER TABLE roundup_settings
    ADD COLUMN custom_days TEXT NOT NULL DEFAULT '1,2,3,4,5',  -- ISO weekdays, 1 = Monday
    ADD COLUMN custom_times TEXT NOT NULL DEFAULT '07:00';      -- HH:MM, comma-separated
