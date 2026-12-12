\getenv app_password RECIPE_APP_PASSWORD
\getenv operator_password RECIPE_OPERATOR_PASSWORD
\getenv provision_password RECIPE_PROVISION_PASSWORD
CREATE ROLE recipe_app LOGIN PASSWORD :'app_password';
CREATE ROLE recipe_operator LOGIN PASSWORD :'operator_password';
CREATE ROLE recipe_provisioner LOGIN PASSWORD :'provision_password';
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
