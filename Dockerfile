FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY DirectoryServer.java .
RUN javac --add-modules jdk.httpserver -d /out DirectoryServer.java

FROM eclipse-temurin:25-jre
WORKDIR /app
COPY --from=build /out /app
ENV PORT=10000
EXPOSE 10000
CMD ["java", "--add-modules", "jdk.httpserver", "-cp", "/app", "DirectoryServer"]
