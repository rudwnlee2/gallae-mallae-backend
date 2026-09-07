package com.gm.benchmark;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.IntStream;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import com.gm.api.ApiApplication;
import com.gm.api.security.jwt.JwtProvider;
import com.gm.api.support.ApiIntegrationTestContainers;
import com.gm.core.domain.group.model.NewGroup;
import com.gm.core.domain.group.service.GroupService;
import com.gm.core.domain.user.model.*;
import com.gm.core.domain.recommendation.model.*;
import com.gm.core.domain.recommendation.port.MenuCurationPort;
import com.gm.core.domain.recommendation.service.MenuRecommendationService;
import com.gm.core.domain.vote.session.model.VoteSessionStatus;
import com.gm.core.domain.vote.candidate.repository.menuvote.MenuVoteRepository;
import com.gm.core.domain.vote.candidate.model.menuvote.MenuVoteState;
import com.gm.core.event.payload.*;
import com.gm.db.domain.user.entity.UserEntity;
import com.gm.db.domain.user.repository.UserJpaRepository;
import com.gm.db.domain.vote.session.entity.VoteSessionEntity;
import com.gm.db.domain.vote.session.repository.VoteSessionJpaRepository;
import com.gm.mq.event.EventEnvelope;
import com.gm.mq.publish.RabbitEventPublisher;
import com.gm.mq.recommendation.RecommendationEventListener;
import com.gm.mq.recommendation.RecommendationQueueConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/** Opt-in experiment; changes only the external AI port and synchronous comparison dispatch. */
@SpringBootTest(classes = ApiApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "spring.rabbitmq.listener.simple.auto-startup=true",
            "spring.rabbitmq.listener.simple.concurrency=8",
            "spring.rabbitmq.listener.simple.max-concurrency=8",
            "spring.rabbitmq.listener.simple.prefetch=1",
            "spring.datasource.hikari.maximum-pool-size=32",
            "spring.security.oauth2.client.registration.benchmark.client-id=benchmark",
            "spring.security.oauth2.client.registration.benchmark.client-secret=benchmark",
            "spring.security.oauth2.client.registration.benchmark.authorization-grant-type=authorization_code",
            "spring.security.oauth2.client.registration.benchmark.redirect-uri=http://127.0.0.1/unused",
            "spring.security.oauth2.client.provider.benchmark.authorization-uri=http://127.0.0.1/unused",
            "spring.security.oauth2.client.provider.benchmark.token-uri=http://127.0.0.1/unused",
            "spring.security.oauth2.client.provider.benchmark.user-info-uri=http://127.0.0.1/unused",
            "spring.security.oauth2.client.provider.benchmark.user-name-attribute=id",
            "logging.level.root=WARN",
            "logging.level.com.gm=WARN"
        })
class RerecommendLatencyBenchmark extends ApiIntegrationTestContainers {
    static final int DELAY_MS = 3000;
    static final double RPS = 2.0;
    static final List<String> EXPECTED_NAMES = IntStream.range(0, 10)
            .mapToObj(i -> String.format("bench-menu-%02d", i)).toList();
    @LocalServerPort int port;
    @Autowired GroupService groups;
    @Autowired UserJpaRepository users;
    @Autowired VoteSessionJpaRepository sessions;
    @Autowired JwtProvider jwt;
    @Autowired JdbcTemplate db;
    @Autowired StringRedisTemplate redis;
    @Autowired MenuVoteRepository menuVotes;
    @Autowired PlatformTransactionManager transactions;
    @Autowired RecommendationEventListener listener;
    @Autowired JacksonJsonMessageConverter converter;
    @Autowired ConnectionFactory rabbitConnection;
    @MockitoBean MenuCurationPort ai;
    @MockitoSpyBean RabbitEventPublisher publisher;
    @MockitoSpyBean MenuRecommendationService recommendation;
    final ObjectMapper json = new ObjectMapper();
    final ConcurrentMap<UUID, Sample> samples = new ConcurrentHashMap<>();
    final ThreadLocal<Sample> active = new ThreadLocal<>();
    final AtomicInteger aiCalls = new AtomicInteger();
    volatile String mode;
    HttpClient http;
    HttpServer mockAi;
    ExecutorService mockThreads;
    Path output;

    static class Sample {
        UUID session, group, user;
        String token, mode, eventId, error = "";
        int round, status, candidates;
        boolean warmup;
        volatile long scheduled, sent, response, published, started, completed, aiNanos;
        final CompletableFuture<Void> done = new CompletableFuture<>();
    }

    @Test
    void compareResponseAndCommittedResultLatency() throws Exception {
        boolean smoke = Boolean.getBoolean("bench.smoke");
        output = Path.of(System.getProperty("bench.output"));
        Files.createDirectories(output);
        // Fail rather than silently overwrite a previous experiment.
        Files.writeString(output.resolve("samples.csv"),
                "mode,round,warmup,session_id,http_status,response_ms,completion_ms,handoff_ms,ai_ms,dispatch_lag_ms,candidates,error,sent_ns,response_ns,published_ns,started_ns,completed_ns\n",
                StandardOpenOption.CREATE_NEW);
        Files.writeString(output.resolve("rounds.csv"), "mode,round,warmup,requests,http_ok,completed,queue_ready,consumer_count\n",
                StandardOpenOption.CREATE_NEW);
        Files.writeString(output.resolve("environment.txt"),
                "started=" + Instant.now() + "\njava=" + System.getProperty("java.version")
                + "\nos=" + System.getProperty("os.name") + " " + System.getProperty("os.version")
                + "\navailableProcessors=" + Runtime.getRuntime().availableProcessors()
                + "\nmaxHeapBytes=" + Runtime.getRuntime().maxMemory()
                + "\nrps=" + RPS + "\naiDelayMs=" + DELAY_MS + "\nconsumers=8\nprefetch=1\nsmoke=" + smoke + "\n");
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        try {
            configureAi();
            configureDispatch();
            seedMenus();
            int rounds = smoke ? 1 : 3;
            for (int round = 1; round <= rounds; round++) {
                List<String> order = round % 2 == 1 ? List.of("sync", "async") : List.of("async", "sync");
                for (String selected : order) {
                    mode = selected;
                    runBatch(round, true, smoke ? 1 : 10);
                    runBatch(round, false, smoke ? 2 : 100);
                }
            }
            Files.writeString(output.resolve("SUCCESS"), "completed=" + Instant.now() + "\naiCalls=" + aiCalls.get() + "\n");
        } finally {
            if (mockAi != null) mockAi.stop(0);
            if (mockThreads != null) mockThreads.shutdownNow();
            http.close();
        }
    }

    void configureAi() throws Exception {
        mockAi = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockThreads = Executors.newFixedThreadPool(16);
        mockAi.setExecutor(mockThreads);
        mockAi.createContext("/curate", exchange -> {
            try (exchange) {
                MenuCurationCommand command = json.readValue(exchange.getRequestBody(), MenuCurationCommand.class);
                try { Thread.sleep(DELAY_MS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                var result = command.candidateMenuNames().stream().sorted().limit(command.maxCount())
                        .map(name -> new CuratedMenu(name, "controlled benchmark result")).toList();
                byte[] body = json.writeValueAsBytes(result);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        mockAi.start();
        doAnswer(call -> {
            long start = System.nanoTime();
            aiCalls.incrementAndGet();
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + mockAi.getAddress().getPort() + "/curate"))
                    .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(call.getArgument(0)))).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) throw new IllegalStateException("mock AI HTTP " + response.statusCode());
            Sample sample = active.get();
            if (sample != null) sample.aiNanos += System.nanoTime() - start;
            return Arrays.asList(json.readValue(response.body(), CuratedMenu[].class));
        }).when(ai).curate(any());
    }

    void configureDispatch() {
        TransactionTemplate fresh = new TransactionTemplate(transactions);
        fresh.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        doAnswer(call -> {
            Sample s = samples.get((UUID) call.getArgument(1));
            if (s != null) { s.started = System.nanoTime(); active.set(s); }
            try { return call.callRealMethod(); }
            finally { active.remove(); }
        }).when(recommendation).generate(any(), any());
        doAnswer(call -> {
            Object event = call.getArgument(0);
            if (event instanceof SurveyRequested requested) {
                Sample s = samples.get(requested.voteSessionId());
                if (s != null) s.published = System.nanoTime();
                if ("sync".equals(mode)) {
                    // Same envelope, inbox, listener, business logic and commits; omit broker transit only.
                    var envelope = EventEnvelope.of(requested.eventType(), requested);
                    if (s != null) s.eventId = envelope.eventId();
                    var message = converter.toMessage(envelope, new MessageProperties());
                    message.getMessageProperties().setMessageId(envelope.eventId());
                    fresh.executeWithoutResult(status -> listener.handle(message));
                    return null;
                }
            }
            if (event instanceof SurveyListReady ready) {
                Sample s = samples.get(ready.voteSessionId());
                // Listener emits this only through AfterCommitExecutor, after candidates/state commit.
                if (s != null) { s.completed = System.nanoTime(); s.done.complete(null); }
            }
            return call.callRealMethod();
        }).when(publisher).publish(any());
    }

    void seedMenus() {
        // These tables belong to this test's create-drop MySQL container only.
        db.update("insert into food_category(id,name,created_at,updated_at) values(UUID_TO_BIN(?),?,now(),now())",
                "00000000-0000-0000-0000-000000000001", "benchmark");
        for (int i = 0; i < 20; i++) {
            db.update("insert into menu(id,category_id,name,created_at,updated_at) values(UUID_TO_BIN(?),UUID_TO_BIN(?),?,now(),now())",
                    new UUID(0, 100 + i).toString(), "00000000-0000-0000-0000-000000000001", String.format("bench-menu-%02d", i));
        }
    }

    Sample fixture(int round, boolean warmup) {
        Sample s = new Sample(); s.mode = mode; s.round = round; s.warmup = warmup;
        s.user = users.saveAndFlush(new UserEntity("bench", "bench", UserStatus.ACTIVE, Provider.NAVER,
                UUID.randomUUID().toString(), "010-0000-0000", "bench@example.invalid", true)).getId();
        s.group = groups.create(new NewGroup(s.user, "bench", "benchmark", 37.5, 127.0,
                1000, LocalTime.NOON, 6)).id();
        s.session = sessions.saveAndFlush(new VoteSessionEntity(s.group, VoteSessionStatus.MENU_SELECTION,
                "benchmark", null, null, null, null)).getId();
        s.token = jwt.createAccessToken(s.user, UserStatus.ACTIVE);
        samples.put(s.session, s);
        return s;
    }

    void runBatch(int round, boolean warmup, int count) throws Exception {
        RabbitAdmin admin = new RabbitAdmin(rabbitConnection);
        var queueBefore = admin.getQueueInfo(RecommendationQueueConfig.RECOMMENDATION_QUEUE);
        assertThat(queueBefore).isNotNull();
        assertThat(queueBefore.getMessageCount()).isZero();
        assertThat(queueBefore.getConsumerCount()).isEqualTo(8);
        List<Sample> batch = IntStream.range(0, count).mapToObj(i -> fixture(round, warmup)).toList();
        int callsBefore = aiCalls.get();
        System.out.printf("BENCH START mode=%s round=%d warmup=%s requests=%d time=%s%n", mode, round, warmup, count, Instant.now());
        try (ExecutorService clients = Executors.newFixedThreadPool(32)) {
            long start = System.nanoTime();
            List<Future<?>> requests = new ArrayList<>();
            for (int i = 0; i < batch.size(); i++) {
                Sample s = batch.get(i);
                s.scheduled = start + (long) (i * 1_000_000_000.0 / RPS);
                long remaining;
                while ((remaining = s.scheduled - System.nanoTime()) > 0) LockSupport.parkNanos(remaining);
                requests.add(clients.submit(() -> request(s)));
            }
            for (Future<?> request : requests) request.get(60, TimeUnit.SECONDS);
            try {
                CompletableFuture.allOf(batch.stream().map(s -> s.done).toArray(CompletableFuture[]::new))
                        .get(60, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                batch.stream().filter(s -> !s.done.isDone()).forEach(s -> s.error += "result_timeout;");
            }
        }
        // Fresh DB queries independently verify results were committed to the intended session.
        for (Sample s : batch) {
            var names = db.queryForList("select m.name from vote_candidate c join menu m on m.id=c.menu_id where c.vote_session_id=UUID_TO_BIN(?) order by m.name",
                    String.class, s.session.toString());
            s.candidates = names.size();
            String status = db.queryForObject("select status from vote_session where id=UUID_TO_BIN(?)", String.class, s.session.toString());
            if (!names.equals(EXPECTED_NAMES) || !"MENU_VOTING".equals(status)) s.error += "result_mismatch;";
            var candidateIds = new HashSet<>(db.queryForList(
                    "select lower(BIN_TO_UUID(id)) from vote_candidate where vote_session_id=UUID_TO_BIN(?)",
                    String.class, s.session.toString()));
            var state = menuVotes.findState(s.session);
            if (state.isEmpty() || state.get().status() != MenuVoteState.Status.OPEN
                    || state.get().counts().size() != 10
                    || !state.get().counts().stream().map(c -> c.candidateId().toString())
                            .collect(java.util.stream.Collectors.toSet()).equals(candidateIds)) {
                s.error += "redis_state_mismatch;";
            }
            if (s.aiNanos < TimeUnit.MILLISECONDS.toNanos(DELAY_MS)) s.error += "ai_delay_missing;";
            if (s.started < s.sent || s.completed < s.started) s.error += "missing_or_invalid_timestamps;";
            appendSample(s);
        }
        var queue = admin.getQueueInfo(RecommendationQueueConfig.RECOMMENDATION_QUEUE);
        long ok = batch.stream().filter(s -> s.status == 204).count();
        long complete = batch.stream().filter(s -> s.completed > 0).count();
        Files.writeString(output.resolve("rounds.csv"), String.format(Locale.ROOT, "%s,%d,%s,%d,%d,%d,%d,%d%n",
                mode, round, warmup, count, ok, complete, queue.getMessageCount(), queue.getConsumerCount()), StandardOpenOption.APPEND);
        System.out.printf("BENCH END mode=%s round=%d warmup=%s HTTP=%d/%d results=%d/%d ready=%d%n",
                mode, round, warmup, ok, count, complete, count, queue.getMessageCount());
        assertThat(batch).allSatisfy(s -> { assertThat(s.status).isEqualTo(204); assertThat(s.error).isEmpty(); });
        assertThat(aiCalls.get() - callsBefore).isEqualTo(count);
        assertThat(queue.getMessageCount()).isZero();
        assertThat(admin.getQueueInfo(RecommendationQueueConfig.RECOMMENDATION_DLQ).getMessageCount()).isZero();
        cleanup(batch);
    }

    void request(Sample s) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/groups/" + s.group
                + "/vote-sessions/" + s.session + "/menu-candidates/re-recommend"))
                .header("Authorization", "Bearer " + s.token).timeout(Duration.ofSeconds(45))
                .PUT(HttpRequest.BodyPublishers.noBody()).build();
        s.sent = System.nanoTime();
        try { s.status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode(); }
        catch (Exception e) { s.error = e.getClass().getSimpleName() + ";"; }
        finally { s.response = System.nanoTime(); }
    }

    void appendSample(Sample s) throws Exception {
        Files.writeString(output.resolve("samples.csv"), String.format(Locale.ROOT,
                "%s,%d,%s,%s,%d,%.3f,%.3f,%.3f,%.3f,%.3f,%d,%s,%d,%d,%d,%d,%d%n", s.mode, s.round, s.warmup, s.session, s.status,
                millis(s.response, s.sent), millis(s.completed, s.sent), millis(s.started, s.published),
                s.aiNanos / 1e6, millis(s.sent, s.scheduled), s.candidates, s.error,
                s.sent, s.response, s.published, s.started, s.completed), StandardOpenOption.APPEND);
    }

    double millis(long end, long start) { return end == 0 || start == 0 ? -1 : (end - start) / 1e6; }

    void cleanup(List<Sample> batch) {
        for (Sample s : batch) {
            menuVotes.delete(s.session);
            redis.delete("ratelimit:async-job:" + s.user);
            db.update("delete from vote_candidate where vote_session_id=UUID_TO_BIN(?)", s.session.toString());
            db.update("delete from vote_session where id=UUID_TO_BIN(?)", s.session.toString());
            db.update("delete from group_member where dining_group_id=UUID_TO_BIN(?)", s.group.toString());
            db.update("delete from dining_group where id=UUID_TO_BIN(?)", s.group.toString());
            db.update("delete from user where id=UUID_TO_BIN(?)", s.user.toString());
            samples.remove(s.session);
        }
        // No other test writes into this disposable database; batches have fully committed.
        db.update("delete from processed_events");
    }
}
