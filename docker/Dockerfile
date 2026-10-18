FROM solr:10.0

USER root

RUN chown -R solr:solr /opt/solr/server/solr-webapp/webapp/WEB-INF/lib /opt/solr/lib

COPY build/jars/ /opt/solr/lib/
COPY docker/log4j2.xml /opt/solr/server/resources/log4j2.xml
COPY docker/log4j2-console.xml /opt/solr/server/resources/log4j2-console.xml
COPY docker/solr.xml /opt/solr/server/solr/solr.xml

USER 8983
