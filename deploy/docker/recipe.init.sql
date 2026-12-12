CREATE ROLE recipe_app LOGIN PASSWORD 'local-recipe-runtime';
CREATE ROLE recipe_operator LOGIN PASSWORD 'local-recipe-operator';
CREATE ROLE recipe_provisioner LOGIN PASSWORD 'local-recipe-provisioner';
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
