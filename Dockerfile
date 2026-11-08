# ---- deps : dépendances Maven, utilisateur non privilégié ----
# Image glibc (pas alpine) pour les binaires Postgres embarqués des tests.
# Postgres refuse de démarrer en root, or Kaniko exécute les RUN en root par défaut :
# tout le build Maven tourne donc sous l'utilisateur « builder ».
FROM maven:3.9-eclipse-temurin-21 AS deps
RUN useradd --create-home --uid 10001 builder && mkdir /app && chown builder:builder /app
USER builder
WORKDIR /app
COPY --chown=builder:builder pom.xml .
RUN mvn -B -q dependency:go-offline

# ---- test : tests unitaires + tests Postgres embarqué ----
# Un test en échec fait échouer le build (CI) et empêche toute publication d'image (deploy).
FROM deps AS test
COPY --chown=builder:builder src ./src
RUN mvn -B test

# ---- build : jar (tests déjà exécutés dans le stage précédent) ----
FROM deps AS build
COPY --chown=builder:builder src ./src
# Dépendance explicite au stage test : même un builder qui saute les stages inutilisés doit le jouer
COPY --from=test --chown=builder:builder /app/target/surefire-reports /tmp/surefire-reports
RUN mvn -B -q package -DskipTests

# ---- image finale ----
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
