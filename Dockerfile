# ---- deps : dépendances Maven, utilisateur non privilégié ----
# Image glibc (pas alpine) pour les binaires Postgres embarqués des tests.
# Postgres refuse de démarrer en root, or Kaniko exécute les RUN en root par défaut :
# tout le build Maven tourne donc sous l'utilisateur « builder ».
FROM maven:3.9-eclipse-temurin-21 AS deps
RUN useradd --create-home --uid 10001 builder && mkdir /app && chown builder:builder /app
USER builder
WORKDIR /app
# Mode batch (pas de barres de progression dans les logs Kaniko)
ENV MAVEN_ARGS="-B"
COPY --chown=builder:builder pom.xml .
RUN mvn -q dependency:go-offline

# ---- test : tests unitaires + tests Postgres embarqué ----
# Un test en échec fait échouer le build (CI) et empêche toute publication d'image (deploy).
FROM deps AS test
COPY --chown=builder:builder src ./src
RUN mvn test

# ---- build : jar ----
# Part du stage test : le dépôt Maven local est déjà rempli (pas de second téléchargement)
# et le build ne peut pas exister si les tests échouent.
FROM test AS build
RUN mvn -q package -DskipTests

# ---- image finale ----
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
