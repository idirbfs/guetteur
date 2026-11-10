# ---- build : dépendances + tests + jar, dans UN SEUL stage ----
# Chaque changement de stage fait sauvegarder puis recharger tout le système de fichiers par Kaniko
# (plusieurs minutes mesurées en CI) : deps/test/build sont donc réunis. Le CI cible ce stage
# (--target=build) ; l'image finale n'est construite que par le déploiement.
#
# Image glibc (pas alpine) pour les binaires Postgres embarqués des tests.
# Postgres refuse de démarrer en root, or Kaniko exécute les RUN en root par défaut :
# tout le build Maven tourne donc sous l'utilisateur « builder ».
FROM maven:3.9-eclipse-temurin-21 AS build
RUN useradd --create-home --uid 10001 builder && mkdir /app && chown builder:builder /app
USER builder
WORKDIR /app
# Mode batch (pas de barres de progression dans les logs Kaniko)
ENV MAVEN_ARGS="-B"

# Couche mise en cache tant que pom.xml ne change pas.
# « dependency:go-offline » seul ne suffit PAS : « mvn test » retéléchargeait ensuite ~190 artefacts
# (jar jboss-logging, provider surefire-junit-platform, lanceur JUnit…) à chaque build. Un test vide
# résout exactement ce qu'un vrai test utilisera, et les tests réels tournent ensuite sans téléchargement.
COPY --chown=builder:builder pom.xml .
RUN mvn -q dependency:go-offline \
 && mkdir -p src/test/java \
 && printf 'import org.junit.jupiter.api.Test;\nclass EchauffementTest { @Test void ok() { } }\n' > src/test/java/EchauffementTest.java \
 && mvn -q test \
 && rm -rf src target

# Un test en échec fait échouer le build (CI) et empêche toute publication d'image (deploy).
# Un test instable est relancé une fois : il passe, mais surefire le signale « Flakes » dans le rapport.
COPY --chown=builder:builder src ./src
RUN mvn test -Dsurefire.rerunFailingTestsCount=1

# Le dépôt Maven local est déjà rempli (pas de second téléchargement) et le jar ne peut pas exister
# si les tests échouent.
RUN mvn -q package -DskipTests

# ---- image finale ----
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
