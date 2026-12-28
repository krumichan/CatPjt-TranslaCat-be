# 공통 컴파일 설정은 일반판과 카탈로그 분리판에 같은 JDK와 Gradle을 사용한다.
FROM eclipse-temurin:21-jdk-jammy AS build
WORKDIR /app

RUN apt-get update && apt-get install -y findutils && rm -rf /var/lib/apt/lists/*

COPY gradlew .
COPY gradle gradle
# settings와 build 스크립트가 적용하는 공개 카탈로그 스크립트도 캐시 단계에 필요하다.
COPY *.gradle ./

RUN chmod +x ./gradlew
RUN ./gradlew dependencies --no-daemon
COPY src src

# 분리판은 일반판이 빌드되더라도 정확히 전용 JAR만 복사한다.
FROM build AS catalog-build
RUN ./gradlew catalogCoreJar -x test --no-daemon && test -s build/libs/core-split.jar

# 버전이 바뀌어도 일반 Boot JAR의 이름을 허용하되, 여러 후보나 plain JAR는 거부한다.
FROM build AS standard-build
RUN set -eu; \
    ./gradlew bootJar -x test --no-daemon; \
    set -- build/libs/spring-boot-translacat-*.jar; \
    test "$#" -eq 1; \
    test -s "$1"; \
    case "$1" in *-plain.jar) exit 1 ;; esac; \
    cp "$1" /app/standard.jar

# 두 제품 모두 기존 JRE, Java trust store, 사전과 실행 인자를 공유한다.
FROM eclipse-temurin:21-jre-jammy AS runtime
WORKDIR /app

# 기존 공인 CA는 유지하고 승인된 서비스 공개 CA만 Java trust store에 추가한다.
COPY deploy/tls/service-ca.pem /tmp/translacat-service-ca.pem
RUN keytool -importcert \
    -noprompt \
    -trustcacerts \
    -alias translacat-service-ca \
    -file /tmp/translacat-service-ca.pem \
    -cacerts \
    -storepass changeit \
    && rm -f /tmp/translacat-service-ca.pem

# Keep persistence-generated LocalDateTime values deterministic in production.
ENV TZ=UTC
RUN mkdir -p /app/dictionaries
COPY sudachi/system_full.dic /app/dictionaries/system_full.dic
EXPOSE 8080
ENTRYPOINT ["java", "-Duser.timezone=UTC", "-jar", "app.jar"]

# BuildKit의 명시적 타깃으로만 분리판을 선택한다. 런타임 프로필은 배포가 설정한다.
FROM runtime AS catalog-split
LABEL io.translacat.core.variant="catalog-split"
COPY --from=catalog-build /app/build/libs/core-split.jar app.jar

# 타깃을 지정하지 않는 기존 호출은 마지막 스테이지의 일반판을 사용한다.
FROM runtime AS standard
LABEL io.translacat.core.variant="standard"
COPY --from=standard-build /app/standard.jar app.jar
