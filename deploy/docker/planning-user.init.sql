\getenv runtime USER_RUNTIME
\getenv capture USER_CAPTURE
\getenv replication USER_REPLICATION
CREATE ROLE user_app LOGIN PASSWORD :'runtime';
CREATE ROLE user_progress_capture LOGIN PASSWORD :'capture';
CREATE ROLE user_progress_replication LOGIN REPLICATION PASSWORD :'replication';
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
