-- A lost confirmation reply leaves the setup usable for an explicit retry.
-- A fresh, fully authenticated login can also resolve this ambiguity.
ALTER TABLE web_bff.activations ADD COLUMN confirm_uncertain boolean NOT NULL DEFAULT false;
