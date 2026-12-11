# ---- build : dépendances, tests et jar dans un seul stage ----
# Le CI (.gitea/workflows/ci.yaml) cible ce stage (--target=build) : un test en échec fait échouer le build.
# Le déploiement passe TESTS=non : la suite a déjà tourné sur la branche.
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /app
ENV MAVEN_ARGS="-B"

# Couche gardée en cache tant que pom.xml ne change pas.
COPY pom.xml .
RUN mvn -q dependency:go-offline

ARG TESTS=oui
COPY src ./src
# RelectureTest lance scripts/plugins/notifier-fichier
COPY scripts/plugins ./scripts/plugins
RUN if [ "$TESTS" = "oui" ]; then mvn -q package; else mvn -q package -DskipTests; fi

# ---- image finale ----
FROM eclipse-temurin:25-jre-alpine
WORKDIR /app
RUN apk add --no-cache monitoring-plugins
COPY --from=build /app/target/*.jar guetteur.jar
USER 10001
ENTRYPOINT ["java", "-jar", "guetteur.jar"]
