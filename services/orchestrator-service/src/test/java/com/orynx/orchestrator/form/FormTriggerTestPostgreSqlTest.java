package com.orynx.orchestrator.form;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_orchestrator",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.flyway.validate-on-migrate=true",
        "orynx.schema.verify-invariants=true",
        "orynx.legacy-migrations.enabled=false",
        "orynx.admission.enabled=false",
        "orynx.outbox.write-enabled=true",
        "orynx.outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "orynx.scheduler.enabled=false",
        "orynx.chain.poller.enabled=false",
        "orynx.forms.poller.enabled=false",
        "orynx.secrets.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class FormTriggerTestPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @BeforeAll
    static void setUtcTimeZoneForPostgres17() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTimeZone() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    private static final KeyPair RSA_KEY_PAIR = generateRsaKeyPair();

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            return gen.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_orch_form_test_m1b")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        String publicPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(RSA_KEY_PAIR.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        registry.add("orynx.jwt.public-key-pem", () -> publicPem);
        registry.add("orynx.jwt.revocation.enabled", () -> "false");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private WorkflowService workflowService;

    @Autowired
    private WorkflowRepository workflowRepository;

    @Autowired
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Autowired
    private com.orynx.orchestrator.workflow.task.WorkflowTaskRepository workflowTaskRepository;

    @Autowired
    private FormSubmissionRepository formSubmissionRepository;

    @Autowired
    private FormTriggerRepository formTriggerRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockBean
    private KafkaProducer kafkaProducer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private String mintJwt(long userId) {
        return "Bearer " + Jwts.builder()
                .setId(UUID.randomUUID().toString())
                .setHeaderParam("kid", "orynx-key-1")
                .setSubject("user" + userId + "@orynx.io")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + 3600_000L))
                .addClaims(Map.of("userId", userId, "role", "USER"))
                .signWith(RSA_KEY_PAIR.getPrivate(), SignatureAlgorithm.RS256)
                .compact();
    }

    private Workflow createSampleWorkflow(long userId, String name) {
        CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
        task.setTaskKey("echo");
        task.setName("Echo");
        task.setTaskType("ECHO");
        task.setExecutionOrder(0);
        task.setConfig(Map.of("message", "hello"));

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName(name);
        req.setGoal("Form trigger test");
        req.setTasks(List.of(task));
        return workflowService.createWorkflow(req, userId);
    }

    private long countOutbox() {
        Long c = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM orchestrator_outbox_events", Long.class);
        return c != null ? c : 0L;
    }

    @AfterEach
    void tearDown() {
        com.orynx.orchestrator.common.security.UserContext.clear();
        formSubmissionRepository.deleteAll();
        formTriggerRepository.deleteAll();
        workflowExecutionRepository.deleteAll();
        workflowTaskRepository.deleteAll();
        workflowRepository.deleteAll();
    }

    @Test
    void formTest_valid_noSideEffects() throws Exception {
        long user1 = 901L;
        String jwt = mintJwt(user1);
        Workflow wf = createSampleWorkflow(user1, "Form Test WF");

        String createBody = """
                {
                  "workflowId": %d,
                  "formKey": "ft-test-%s",
                  "name": "FT Test",
                  "description": "desc",
                  "fields": [
                    {"name":"email","label":"Email","type":"email","required":true},
                    {"name":"company","label":"Company","type":"text","required":true}
                  ]
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();
        long triggerId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        long beforeSubmissions = formSubmissionRepository.count();
        long beforeExec = workflowExecutionRepository.count();
        long beforeOutbox = countOutbox();

        String testPayload = """
                {"email":"test@example.com","company":"OrynX"}
                """;
        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/forms/triggers/" + triggerId + "/test")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(testPayload))
                .andExpect(status().isOk())
                .andExpect(result -> {
                    JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                    assertThat(body.get("valid").asBoolean()).isTrue();
                });

        assertThat(formSubmissionRepository.count()).isEqualTo(beforeSubmissions);
        assertThat(workflowExecutionRepository.count()).isEqualTo(beforeExec);
        assertThat(countOutbox()).isEqualTo(beforeOutbox);
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void formTest_invalidFields_noSideEffects() throws Exception {
        long user1 = 902L;
        String jwt = mintJwt(user1);
        Workflow wf = createSampleWorkflow(user1, "Form Test WF2");

        String createBody = """
                {
                  "workflowId": %d,
                  "formKey": "ft-test2-%s",
                  "name": "FT Test 2",
                  "fields": [
                    {"name":"email","label":"Email","type":"email","required":true}
                  ]
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();
        long triggerId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        long beforeSubmissions = formSubmissionRepository.count();
        long beforeExec = workflowExecutionRepository.count();
        long beforeOutbox = countOutbox();

        String testPayload = """
                {"email":"not-an-email"}
                """;
        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/forms/triggers/" + triggerId + "/test")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(testPayload))
                .andExpect(status().isOk())
                .andExpect(result -> {
                    JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                    assertThat(body.get("valid").asBoolean()).isFalse();
                    assertThat(body.has("issues")).isTrue();
                });

        assertThat(formSubmissionRepository.count()).isEqualTo(beforeSubmissions);
        assertThat(workflowExecutionRepository.count()).isEqualTo(beforeExec);
        assertThat(countOutbox()).isEqualTo(beforeOutbox);
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void formTest_unauthenticated_returns401() throws Exception {
        mockMvc.perform(post("/api/v1/forms/triggers/999/test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void formTest_disabledTrigger_stillValidates_noSideEffects() throws Exception {
        long user1 = 903L;
        String jwt = mintJwt(user1);
        Workflow wf = createSampleWorkflow(user1, "Form Test WF3");

        String createBody = """
                {
                  "workflowId": %d,
                  "formKey": "ft-test3-%s",
                  "name": "FT Test 3",
                  "fields": [
                    {"name":"email","label":"Email","type":"email","required":true}
                  ]
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();
        long triggerId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        mockMvc.perform(post("/api/v1/forms/triggers/" + triggerId + "/disable")
                        .header("Authorization", jwt))
                .andExpect(status().isOk());

        long beforeSubmissions = formSubmissionRepository.count();
        long beforeExec = workflowExecutionRepository.count();
        long beforeOutbox = countOutbox();

        String testPayload = """
                {"email":"test@example.com"}
                """;
        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/forms/triggers/" + triggerId + "/test")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(testPayload))
                .andExpect(status().isOk())
                .andExpect(result -> {
                    JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                    assertThat(body.get("valid").asBoolean()).isTrue();
                });

        assertThat(formSubmissionRepository.count()).isEqualTo(beforeSubmissions);
        assertThat(workflowExecutionRepository.count()).isEqualTo(beforeExec);
        assertThat(countOutbox()).isEqualTo(beforeOutbox);
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void formTest_crossOwner_returns404() throws Exception {
        long user1 = 910L;
        long user2 = 911L;
        String jwt1 = mintJwt(user1);
        String jwt2 = mintJwt(user2);
        Workflow wf = createSampleWorkflow(user1, "Form Test WF4");

        String createBody = """
                {
                  "workflowId": %d,
                  "formKey": "ft-test4-%s",
                  "name": "FT Test 4",
                  "fields": [{"name":"email","label":"Email","type":"email","required":true}]
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", jwt1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();
        long triggerId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/forms/triggers/" + triggerId + "/test")
                        .header("Authorization", jwt2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"test@example.com\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void formTest_nonexistent_returns404() throws Exception {
        String jwt = mintJwt(912L);
        mockMvc.perform(post("/api/v1/forms/triggers/999999/test")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"test@example.com\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void formTest_invalidPayload_notJson_noSideEffects() throws Exception {
        long user1 = 913L;
        String jwt = mintJwt(user1);
        Workflow wf = createSampleWorkflow(user1, "Form Test WF5");

        String createBody = """
                {
                  "workflowId": %d,
                  "formKey": "ft-test5-%s",
                  "name": "FT Test 5",
                  "fields": [{"name":"email","label":"Email","type":"email","required":true}]
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();
        long triggerId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        long beforeSubmissions = formSubmissionRepository.count();
        long beforeExec = workflowExecutionRepository.count();
        long beforeOutbox = countOutbox();

        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/forms/triggers/" + triggerId + "/test")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("not-json"))
                .andExpect(status().isOk())
                .andExpect(result -> {
                    JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                    assertThat(body.get("valid").asBoolean()).isFalse();
                    assertThat(body.has("issues")).isTrue();
                });

        assertThat(formSubmissionRepository.count()).isEqualTo(beforeSubmissions);
        assertThat(workflowExecutionRepository.count()).isEqualTo(beforeExec);
        assertThat(countOutbox()).isEqualTo(beforeOutbox);
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void formTest_invalidFieldType_noSideEffects() throws Exception {
        long user1 = 914L;
        String jwt = mintJwt(user1);
        Workflow wf = createSampleWorkflow(user1, "Form Test WF6");

        String createBody = """
                {
                  "workflowId": %d,
                  "formKey": "ft-test6-%s",
                  "name": "FT Test 6",
                  "fields": [{"name":"count","label":"Count","type":"number","required":true}]
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();
        long triggerId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        long beforeSubmissions = formSubmissionRepository.count();
        long beforeExec = workflowExecutionRepository.count();
        long beforeOutbox = countOutbox();

        reset(kafkaProducer);
        mockMvc.perform(post("/api/v1/forms/triggers/" + triggerId + "/test")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"count\":\"not-a-number\"}"))
                .andExpect(status().isOk())
                .andExpect(result -> {
                    JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
                    assertThat(body.get("valid").asBoolean()).isFalse();
                    assertThat(body.has("issues")).isTrue();
                });

        assertThat(formSubmissionRepository.count()).isEqualTo(beforeSubmissions);
        assertThat(workflowExecutionRepository.count()).isEqualTo(beforeExec);
        assertThat(countOutbox()).isEqualTo(beforeOutbox);
        verifyNoInteractions(kafkaProducer);
    }

    @Test
    void formTest_concurrentValid_noSideEffects() throws Exception {
        long user1 = 915L;
        String jwt = mintJwt(user1);
        Workflow wf = createSampleWorkflow(user1, "Form Test WF Concurrent");

        String createBody = """
                {
                  "workflowId": %d,
                  "formKey": "ft-test-conc-%s",
                  "name": "FT Test Concurrent",
                  "fields": [{"name":"email","label":"Email","type":"email","required":true}]
                }
                """.formatted(wf.getId(), UUID.randomUUID().toString().substring(0, 8));
        MvcResult createRes = mockMvc.perform(post("/api/v1/forms/triggers")
                        .header("Authorization", jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andReturn();
        long triggerId = objectMapper.readTree(createRes.getResponse().getContentAsString()).get("id").asLong();

        long beforeSubmissions = formSubmissionRepository.count();
        long beforeExec = workflowExecutionRepository.count();
        long beforeOutbox = countOutbox();

        int threads = 5;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            reset(kafkaProducer);
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    ready.countDown();
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    MvcResult res = mockMvc.perform(post("/api/v1/forms/triggers/" + triggerId + "/test")
                                    .header("Authorization", jwt)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"email\":\"test@example.com\"}"))
                            .andReturn();
                    int sc = res.getResponse().getStatus();
                    if (sc == 200) {
                        JsonNode body = objectMapper.readTree(res.getResponse().getContentAsString());
                        assertThat(body.get("valid").asBoolean()).isTrue();
                    }
                    return sc;
                });
            }
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> task : tasks) {
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Integer> future : futures) {
                assertThat(future.get(15, TimeUnit.SECONDS)).isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(formSubmissionRepository.count()).isEqualTo(beforeSubmissions);
        assertThat(workflowExecutionRepository.count()).isEqualTo(beforeExec);
        assertThat(countOutbox()).isEqualTo(beforeOutbox);
        verifyNoInteractions(kafkaProducer);
    }
}
