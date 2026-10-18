FROM solr:10.0

USER root

RUN chown -R solr:solr /opt/solr/server/solr-webapp/webapp/WEB-INF/lib /opt/solr/lib

COPY build/jars/*.jar /opt/solr/lib/
COPY build/jars/dependencies/ /opt/solr/lib/
COPY ci/log4j2.xml /opt/solr/server/resources/log4j2.xml
COPY ci/log4j2.xml /opt/solr/server/resources/log4j2-console.xml
COPY ci/solr.xml /opt/solr/server/solr/solr.xml

USER 8983
