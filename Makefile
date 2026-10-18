COMPOSE    := docker compose -f compose/docker-compose.yaml
ZK_HOST    := zoo1:2181,zoo2:2181,zoo3:2181
CONFIGSETS ?= $(notdir $(patsubst %/,%,$(wildcard configs/*/)))

.PHONY: build test image up configs dev down logs clean

build:
	./gradlew assemble

test:
	./gradlew check

image: build
	$(COMPOSE) build

up: image
	$(COMPOSE) up -d --wait

configs:
	@for cfg in $(CONFIGSETS); do \
		$(COMPOSE) exec solr1 solr zk upconfig -z $(ZK_HOST) -n $$cfg -d /configs/$$cfg || exit 1; \
	done

dev: up configs

down:
	$(COMPOSE) down

logs:
	$(COMPOSE) logs -f

clean:
	$(COMPOSE) down -v
	./gradlew clean
