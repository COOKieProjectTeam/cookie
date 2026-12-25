\getenv database POSTGRES_DB
\getenv owner_password WEB_BFF_OWNER_PASSWORD
\getenv app_password WEB_BFF_APP_PASSWORD
\getenv binding COOKIE_WEB_BFF_BINDING

CREATE ROLE web_bff_owner LOGIN PASSWORD :'owner_password';
CREATE ROLE web_bff_app LOGIN PASSWORD :'app_password';
ALTER DATABASE :"database" OWNER TO web_bff_owner;
ALTER DATABASE :"database" SET web_bff.bootstrap_binding = :'binding';
REVOKE ALL ON DATABASE :"database" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"database" TO web_bff_app;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
