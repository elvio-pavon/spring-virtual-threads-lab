.PHONY: verify test up down experiment

MODE ?= virtual
SCENARIO ?= db

verify:
	./mvnw -B verify

test: verify

up:
	docker compose up -d --wait

down:
	docker compose down

# Knobs such as VUS, DURATION, DELAY_MS, HIKARI_MAX_POOL_SIZE are environment
# variables of scripts/run-experiment.sh. Example:
#   HIKARI_MAX_POOL_SIZE=2 make experiment MODE=virtual SCENARIO=db
experiment:
	./scripts/run-experiment.sh $(MODE) $(SCENARIO)
