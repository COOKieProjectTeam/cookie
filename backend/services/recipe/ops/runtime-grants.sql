-- Use the same effective privilege matrix at migration and on live readiness probes.
DO $$
DECLARE r name;
BEGIN
 FOREACH r IN ARRAY ARRAY['recipe_app','recipe_operator','recipe_provisioner'] LOOP
  IF public.recipe_privileges_ok(r) IS DISTINCT FROM true THEN
    RAISE EXCEPTION 'Unsafe runtime privileges for %',r;
  END IF;
 END LOOP;
END $$;
