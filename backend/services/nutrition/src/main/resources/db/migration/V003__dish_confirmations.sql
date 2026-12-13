ALTER TABLE meals ADD CONSTRAINT meals_owner_id UNIQUE (user_id,id);

CREATE TABLE meal_dish_confirmations (
    user_id uuid NOT NULL,
    meal_id uuid NOT NULL,
    client_generated_id uuid NOT NULL,
    request_hash varchar(64) NOT NULL CHECK (request_hash ~ '^[0-9a-f]{64}$'),
    dish_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id,meal_id,client_generated_id),
    UNIQUE (user_id,meal_id,dish_id),
    FOREIGN KEY (user_id,meal_id) REFERENCES meals(user_id,id)
);
