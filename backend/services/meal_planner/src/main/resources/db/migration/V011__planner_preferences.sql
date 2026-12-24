CREATE TABLE planner_preferences (
    account_id uuid PRIMARY KEY REFERENCES planner_accounts ON DELETE CASCADE,
    revision bigint NOT NULL CHECK (revision > 1),
    meal_template text[] NOT NULL,
    avoided_ingredients uuid[] NOT NULL CHECK (cardinality(avoided_ingredients)<=256 AND
        (cardinality(avoided_ingredients)=0 OR array_ndims(avoided_ingredients)=1) AND
        array_position(avoided_ingredients,NULL) IS NULL),
    weekday_active_minutes integer CHECK (weekday_active_minutes>0),
    weekend_active_minutes integer CHECK (weekend_active_minutes>0),
    preferred_difficulty text CHECK (preferred_difficulty IN ('EASY','MEDIUM','HARD')),
    batch_cooking_preference text NOT NULL CHECK (batch_cooking_preference IN ('FRESH','SOMETIMES','BATCH')),
    CHECK (array_ndims(meal_template)=1 AND cardinality(meal_template) BETWEEN 2 AND 4 AND
        meal_template <@ ARRAY['BREAKFAST','LUNCH','DINNER','SNACK'] AND
        cardinality(meal_template) = ('BREAKFAST'=ANY(meal_template))::int + ('LUNCH'=ANY(meal_template))::int
            + ('DINNER'=ANY(meal_template))::int + ('SNACK'=ANY(meal_template))::int)
);
GRANT SELECT, INSERT, UPDATE(revision,meal_template,avoided_ingredients,weekday_active_minutes,
    weekend_active_minutes,preferred_difficulty,batch_cooking_preference) ON planner_preferences TO meal_planner_app;
INSERT INTO planner_privileges VALUES ('planner_preferences','si',
    '{revision,meal_template,avoided_ingredients,weekday_active_minutes,weekend_active_minutes,preferred_difficulty,batch_cooking_preference}');
