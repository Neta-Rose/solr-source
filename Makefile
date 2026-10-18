COMPOSE    := docker compose -f compose/docker-compose.yaml

comma := ,
c     ?= $(subst $(space),$(comma),$(notdir $(patsubst %/,%,$(wildcard configs/*/))))

.PHONY: build image up down dev setup clean logs

build:
	.\gradlew build

image: build
	$(COMPOSE) build

up: image
	$(COMPOSE) up -d --wait

dev: up setup

setup:
	$(foreach cfg,$(subst $(comma), ,$(c)),\
		$(COMPOSE) exec solr1 solr zk upconfig -z zoo1:2181,zoo2:2181,zoo3:2181 -n $(cfg) -d /configs/$(cfg) ;)

down:
	$(COMPOSE) down

logs:
	$(COMPOSE) logs -f

clean:
	$(COMPOSE) down -v
	./gradlew clean
