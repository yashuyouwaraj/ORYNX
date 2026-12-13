@echo off
cd "D:\Full Stack\Project\OrynX\services\orchestrator-service"
set SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/orynx
set SPRING_DATASOURCE_USERNAME=postgres
set SPRING_DATASOURCE_PASSWORD=Iamking1947
.\mvnw flyway:migrate