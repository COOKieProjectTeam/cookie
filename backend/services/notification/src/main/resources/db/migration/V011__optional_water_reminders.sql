-- Keep existing users' settings. Recording a drink or setting a water
-- reference does not subscribe a new account to notifications.
ALTER TABLE settings ALTER COLUMN water_enabled SET DEFAULT false;
