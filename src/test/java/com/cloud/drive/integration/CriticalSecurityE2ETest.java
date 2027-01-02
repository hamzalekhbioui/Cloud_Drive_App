package com.cloud.drive.integration;

import com.azure.storage.blob.BlobServiceClient;
import com.cloud.drive.dto.folder.UpdateFolderRequest;
import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.FileEntity;
import com.cloud.drive.repository.FileRepository;
import com.cloud.drive.repository.SubscriptionRepository;
import com.cloud.drive.security.admin.AdminPrincipal;
import com.cloud.drive.service.FileCleanupService;
import com.cloud.drive.service.FilePurgeService;
import com.cloud.drive.service.FileService;
import com.cloud.drive.service.FolderService;
import com.cloud.drive.service.SubscriptionService;
import com.cloud.drive.service.admin.AdminBillingService;
import com.cloud.drive.service.admin.AdminFileService;
import com.cloud.drive.storage.StorageService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end security coverage against the same PostgreSQL migrations and Azure
 * Blob protocol used in production. Cleanup race tests also inject storage delays and failures.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers(parallel = true)
class CriticalSecurityE2ETest {

    private static final String STORAGE_ACCOUNT = "cloudtest";
    private static final String STORAGE_KEY = Base64.getEncoder().encodeToString(
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
                    .getBytes(StandardCharsets.UTF_8));
    private static final String CONTAINER_NAME = "e2e-files";
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16.4-alpine")
            .withDatabaseName("clouddrive_e2e")
            .withUsername("clouddrive")
            .withPassword("clouddrive");

    @Container
    static final GenericContainer<?> AZURITE = new GenericContainer<>(
            DockerImageName.parse("mcr.microsoft.com/azure-storage/azurite:3.35.0"))
            .withEnv("AZURITE_ACCOUNTS", STORAGE_ACCOUNT + ":" + STORAGE_KEY)
            .withCommand("azurite-blob", "--blobHost", "0.0.0.0", "--blobPort", "10000",
                    "--skipApiVersionCheck")
            .withExposedPorts(10000)
            .waitingFor(Wait.forListeningPort());

    @DynamicPropertySource
    static void containerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("azure.storage.enabled", () -> "true");
        registry.add("azure.storage.connection-string", CriticalSecurityE2ETest::azuriteConnectionString);
        registry.add("azure.storage.container-name", () -> CONTAINER_NAME);
        registry.add("admin.bootstrap.enabled", () -> "false");
        registry.add("app.upload.cleanup-delay-ms", () -> "3600000");
        registry.add("app.trash.cleanup-initial-delay-ms", () -> "3600000");
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private FileRepository fileRepository;
    @Autowired private FileService fileService;
    @Autowired private FolderService folderService;
    @Autowired private AdminFileService adminFiles;
    @Autowired private FileCleanupService cleanup;
    @Autowired private FilePurgeService filePurgeService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private StorageService storage;
    @Autowired private SubscriptionRepository subscriptionRepository;
    @Autowired private SubscriptionService subscriptionService;
    @Autowired private AdminBillingService billing;
    @Autowired private BlobServiceClient blobServiceClient;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @BeforeEach
    void resetDatabase() {
        jdbcTemplate.execute("TRUNCATE TABLE users, files, folders, teams, subscriptions, admin_audit_log RESTART IDENTITY CASCADE");
    }

    @Test
    void multipartUploadCommitsOnceAndFailedTransferPreservesExistingQuota() throws Exception {
        String email = "multipart@example.com";
        String owner = register(email);
        JsonNode uploaded = json(mockMvc.perform(multipart("/api/files/upload")
                        .file(new MockMultipartFile("file", "pixel.png", "image/png", PNG))
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE")).andReturn());
        FileEntity stored = fileRepository.findById(uploaded.get("id").asLong()).orElseThrow();
        assertThat(stored.getUploadExpiresAt()).isNull();
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(PNG.length);
        assertThat(blobServiceClient.getBlobContainerClient(CONTAINER_NAME)
                .getBlobClient(stored.getBlobFileName()).downloadContent().toBytes()).isEqualTo(PNG);

        MockMultipartFile broken = new MockMultipartFile("file", "broken.png", "image/png", PNG) {
            private int reads;

            @Override
            public InputStream getInputStream() throws IOException {
                if (++reads == 1) return super.getInputStream(); // MIME detection
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(fileRepository.findByUserIdAndStatusAndDeletedAtIsNull(email, "PENDING")).hasSize(1);
                assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(2L * PNG.length);
                throw new IOException("Multipart stream failed");
            }
        };
        assertThatThrownBy(() -> fileService.uploadFile(broken, email, null))
                .isInstanceOf(IOException.class).hasMessage("Multipart stream failed");
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(PNG.length);
        assertThat(fileRepository.findAll()).extracting(FileEntity::getId).containsExactly(stored.getId());
    }

    @Test
    void multipartActivationFailureRemovesUploadedBlobAndReservation() throws Exception {
        String email = "activation@example.com";
        register(email);
        MockMultipartFile file = new MockMultipartFile("file", "reject.png", "image/png", PNG);
        // Force a real PostgreSQL failure on activation, after Azurite accepted the upload.
        jdbcTemplate.execute("""
                ALTER TABLE files ADD CONSTRAINT test_reject_activation
                CHECK (original_file_name <> 'reject.png' OR status <> 'ACTIVE')
                """);
        try {
            assertThatThrownBy(() -> fileService.uploadFile(file, email, null))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasStackTraceContaining("test_reject_activation");
        } finally {
            jdbcTemplate.execute("ALTER TABLE files DROP CONSTRAINT test_reject_activation");
        }
        assertThat(subscriptionService.getStorageUsedBytes(email)).isZero();
        assertThat(fileRepository.count()).isZero();
        assertThat(blobServiceClient.getBlobContainerClient(CONTAINER_NAME).listBlobs().stream()
                .noneMatch(blob -> blob.getName().startsWith(email + "/"))).isTrue();
    }

    @Test
    void folderMovesValidateTheFullAncestryAndAllowReturningToRoot() throws Exception {
        String owner = register("tree@example.com");
        long root = createFolder(owner, "root", null);
        long child = createFolder(owner, "child", root);
        long leaf = createFolder(owner, "leaf", child);
        for (long target : new long[]{root, child, leaf}) {
            mockMvc.perform(patch("/api/folders/{id}", root).header("Authorization", bearer(owner))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("name", "invalid", "parentId", target))))
                    .andExpect(status().isBadRequest());
        }
        assertThat(jdbcTemplate.queryForObject("SELECT name FROM folders WHERE id=?", String.class, root))
                .isEqualTo("root");
        mockMvc.perform(patch("/api/folders/{id}", child).header("Authorization", bearer(owner))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"detached\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(patch("/api/folders/{id}", root).header("Authorization", bearer(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", "moved", "parentId", leaf))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.parentId").value(leaf));
    }

    @Test
    void existingCyclesAndCrossOwnerAncestorsRejectNewChildrenAndMoves() throws Exception {
        String owner = register("cycle@example.com");
        long root = createFolder(owner, "root", null);
        long child = createFolder(owner, "child", root);
        long other = createFolder(owner, "other", null);
        String request = objectMapper.writeValueAsString(Map.of("name", "new", "parentId", child));
        jdbcTemplate.update("UPDATE folders SET parent_id=? WHERE id=?", child, root);
        mockMvc.perform(post("/api/folders").header("Authorization", bearer(owner))
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isConflict());
        mockMvc.perform(patch("/api/folders/{id}", other).header("Authorization", bearer(owner))
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isConflict());
        jdbcTemplate.update("UPDATE folders SET parent_id=NULL, user_id='other@example.com' WHERE id=?", root);
        mockMvc.perform(patch("/api/folders/{id}", other).header("Authorization", bearer(owner))
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isForbidden());
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM folders", Long.class)).isEqualTo(3);
    }

    @Test
    void teamMovesUseTheTeamBoundaryAcrossDifferentFolderCreators() {
        String admin = "admin@example.com";
        jdbcTemplate.update("INSERT INTO teams(id, name, owner_email) VALUES (10, 'team', 'owner@example.com')");
        jdbcTemplate.update("""
                INSERT INTO team_members(team_id, user_email, role, status) VALUES
                (10, ?, 'ADMIN', 'ACTIVE'), (10, 'member@example.com', 'MEMBER', 'ACTIVE')
                """, admin);
        jdbcTemplate.update("""
                INSERT INTO folders(id, name, user_id, team_id, parent_id) VALUES
                (1, 'root', 'owner@example.com', 10, NULL), (2, 'child', 'member@example.com', 10, 1),
                (3, 'other', 'owner@example.com', 10, NULL), (4, 'outside', 'admin@example.com', 11, NULL)
                """);
        assertThat(folderService.update(3L, admin, moveFolder("other", 2)).getParentId()).isEqualTo(2);
        assertThatThrownBy(() -> folderService.update(1L, admin, moveFolder("root", 3)))
                .isInstanceOf(ApiException.class).hasMessageContaining("descendants");
        assertThatThrownBy(() -> folderService.update(1L, admin, moveFolder("root", 4)))
                .isInstanceOf(ApiException.class).hasMessageContaining("outside");
        assertThatThrownBy(() -> folderService.update(3L, "member@example.com", moveFolder("other", 1)))
                .isInstanceOf(ApiException.class).hasMessageContaining("Insufficient permissions");
    }

    @Test
    void opposingMovesWaitForTheFirstCommitAndThenRejectTheCycle() throws Exception {
        String email = "moves@example.com";
        String token = register(email);
        long a = createFolder(token, "a", null);
        long b = createFolder(token, "b", null);
        var tx = new TransactionTemplate(transactionManager);
        var secondPid = new CompletableFuture<Integer>();
        var second = tx.execute(first -> {
            folderService.update(a, email, moveFolder("a", b));
            var pending = CompletableFuture.runAsync(() -> tx.executeWithoutResult(next -> {
                secondPid.complete(jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class));
                folderService.update(b, email, moveFolder("b", a));
            }));
            int pid = secondPid.orTimeout(10, TimeUnit.SECONDS).join();
            // Observe the database lock rather than assuming the two requests overlapped.
            await().pollInSameThread().atMost(10, TimeUnit.SECONDS).until(() -> Boolean.TRUE.equals(
                    jdbcTemplate.queryForObject("SELECT pg_backend_pid() = ANY(pg_blocking_pids(?))", Boolean.class, pid)));
            return pending;
        });
        assertThatThrownBy(() -> second.get(10, TimeUnit.SECONDS))
                .hasCauseInstanceOf(ApiException.class).hasStackTraceContaining("descendants");
        assertThat(jdbcTemplate.queryForObject("SELECT parent_id FROM folders WHERE id=?", Long.class, a)).isEqualTo(b);
        assertThat(jdbcTemplate.queryForObject("SELECT parent_id FROM folders WHERE id=?", Long.class, b)).isNull();
    }

    private UpdateFolderRequest moveFolder(String name, long parentId) {
        UpdateFolderRequest request = new UpdateFolderRequest();
        request.setName(name);
        request.setParentId(parentId);
        return request;
    }

    private long createFolder(String token, String name, Long parentId) throws Exception {
        var body = parentId == null ? Map.of("name", name) : Map.of("name", name, "parentId", parentId);
        return json(mockMvc.perform(post("/api/folders").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated()).andReturn()).get("id").asLong();
    }

    @Test
    void directUploadRunsRealMigrationsAndRoundTripsThroughAzurite() throws Exception {
        assertThat(jdbcTemplate.queryForObject(
                "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank DESC LIMIT 1",
                String.class)).isEqualTo("20");
        assertThat(jdbcTemplate.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public'", String.class))
                .contains("idx_files_user_active_created_id", "idx_files_user_starred_created_id",
                        "idx_files_user_trash_deleted_id", "idx_files_team_active_created_id",
                        "idx_file_shares_recipient_active_created_id");

        String owner = register("owner@example.com");
        UploadedFile uploaded = upload(owner, "pixel.png", PNG, null);

        mockMvc.perform(get("/api/files/me")
                        .param("size", "500")
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.size").value(100))
                .andExpect(jsonPath("$.content[0].id").value(uploaded.id()));

        FileEntity stored = fileRepository.findById(uploaded.id()).orElseThrow();
        assertThat(stored.getStatus()).isEqualTo("ACTIVE");
        assertThat(stored.getUrl()).contains("sig=");

        var blob = blobServiceClient.getBlobContainerClient(CONTAINER_NAME)
                .getBlobClient(uploaded.blobKey());
        assertThat(blob.exists()).isTrue();
        assertThat(blob.getProperties().getContentType()).isEqualTo("image/png");
        assertThat(blob.getProperties().getContentDisposition()).isEqualTo("attachment");
        assertThat(blob.getProperties().getCacheControl()).isEqualTo("no-store");

        MvcResult streaming = mockMvc.perform(get("/api/files/{id}/stream", uploaded.id())
                        .header("Authorization", bearer(owner)))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(streaming))
                .andExpect(status().isOk())
                .andExpect(content().bytes(PNG));
    }

    @Test
    void retryingCommitReturnsTheSameFileAndChargesQuotaOnce() throws Exception {
        String email = "retry@example.com";
        String owner = register(email);
        String other = register("other@example.com");
        UploadedFile uploaded = upload(owner, "pixel.png", PNG, null);

        mockMvc.perform(post("/api/files/upload/{id}/commit", uploaded.id())
                        .header("Authorization", bearer(other)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/files/upload/{id}/commit", uploaded.id())
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(uploaded.id()))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.url").isNotEmpty());
        mockMvc.perform(delete("/api/files/upload/{id}", uploaded.id())
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isConflict());
        assertThat(fileRepository.count()).isOne();
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(PNG.length);
    }

    @Test
    void cancellingAfterLostPutResponseReleasesQuotaBeforeMultipartFallback() throws Exception {
        String email = "fallback@example.com";
        String owner = register(email);
        JsonNode target = beginUpload(owner, "pixel.png", PNG.length, null);
        putBlob(target.get("writeUrl").asText(), PNG, "image/png");
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(PNG.length);

        mockMvc.perform(delete("/api/files/upload/{id}", target.get("uploadId").asLong())
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isNoContent());
        assertThat(fileRepository.count()).isZero();
        assertThat(subscriptionService.getStorageUsedBytes(email)).isZero();
        assertThat(blobServiceClient.getBlobContainerClient(CONTAINER_NAME)
                .getBlobClient(target.get("blobKey").asText()).exists()).isFalse();

        mockMvc.perform(multipart("/api/files/upload")
                        .file(new MockMultipartFile("file", "pixel.png", "image/png", PNG))
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        assertThat(fileRepository.count()).isOne();
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(PNG.length);
    }

    @Test
    void forgedUploadSizeIsRejectedAndCompensatedInStorageAndQuota() throws Exception {
        String owner = register("owner@example.com");
        JsonNode target = beginUpload(owner, "forged.txt", 12, null);
        putBlob(target.get("writeUrl").asText(), "short".getBytes(StandardCharsets.UTF_8), "text/plain");

        mockMvc.perform(post("/api/files/upload/{id}/commit", target.get("uploadId").asLong())
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isBadRequest());

        assertThat(fileRepository.findById(target.get("uploadId").asLong())).isEmpty();
        assertThat(subscriptionRepository.findByUserEmail("owner@example.com").orElseThrow().getUsedBytes())
                .isZero();
        assertThat(blobServiceClient.getBlobContainerClient(CONTAINER_NAME)
                .getBlobClient(target.get("blobKey").asText()).exists()).isFalse();
    }

    @Test
    void contentMismatchRemovesOnlyTheRejectedBlobAndItsReservation() throws Exception {
        String email = "mime@example.com";
        String token = register(email);
        UploadedFile keep = upload(token, "keep.png", PNG, null);
        JsonNode pending = beginUpload(token, "wrong.pdf", PNG.length, null);
        putBlob(pending.get("writeUrl").asText(), PNG, "application/pdf");
        long id = pending.get("uploadId").asLong();

        mockMvc.perform(post("/api/files/upload/{id}/commit", id).header("Authorization", bearer(token)))
                .andExpect(status().isUnsupportedMediaType());

        var container = blobServiceClient.getBlobContainerClient(CONTAINER_NAME);
        assertThat(container.getBlobClient(pending.get("blobKey").asText()).exists()).isFalse();
        assertThat(container.getBlobClient(keep.blobKey()).downloadContent().toBytes()).isEqualTo(PNG);
        assertThat(fileRepository.findById(id)).isEmpty();
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(PNG.length);
    }

    @Test
    void adminPurgeImmediatelyReleasesOnlyTheOwnersPurgedBytes() throws Exception {
        String email = "purge@example.com";
        String token = register(email);
        AdminPrincipal admin = new AdminPrincipal(5L, "admin@example.com", "Admin");
        UploadedFile target = upload(token, "target.png", PNG, null);
        UploadedFile keep = upload(token, "keep.png", PNG, null);
        createPublicShare(token, target.id());
        createPublicShare(token, keep.id());

        adminFiles.softDelete(target.id());
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(2L * PNG.length);
        adminFiles.restore(target.id());
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(2L * PNG.length);

        adminFiles.purge(target.id(), admin, "127.0.0.1");

        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(PNG.length);
        assertThat(fileRepository.findById(target.id())).isEmpty();
        assertThat(blobServiceClient.getBlobContainerClient(CONTAINER_NAME)
                .getBlobClient(target.blobKey()).exists()).isFalse();
        assertThat(jdbcTemplate.queryForList("SELECT file_id FROM file_shares", Long.class))
                .containsExactly(keep.id());
        assertThatThrownBy(() -> adminFiles.purge(target.id(), admin, "127.0.0.1"))
                .isInstanceOf(ApiException.class).hasMessage("File not found");
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(PNG.length);
        assertThat(jdbcTemplate.queryForList(
                "SELECT target_id FROM admin_audit_log WHERE action = 'FILE_PURGE' AND admin_id = 5", String.class))
                .containsExactly(String.valueOf(target.id()));
    }

    @Test
    void adminPurgeOfLegacyFileDoesNotRequireOrCreateASubscription() {
        FileEntity legacy = new FileEntity();
        legacy.setUserId("legacy@example.com");
        legacy.setSize(512L);
        legacy.setOriginalFileName("legacy.txt");
        Long id = fileRepository.save(legacy).getId();

        adminFiles.purge(id);

        assertThat(fileRepository.findById(id)).isEmpty();
        assertThat(subscriptionRepository.findByUserEmail(legacy.getUserId())).isEmpty();
    }

    @Test
    void adminPurgeReleasesPendingUploadReservationEvenBeforeBlobExists() throws Exception {
        String email = "pending-purge@example.com";
        String token = register(email);
        long id = beginUpload(token, "pending.png", PNG.length, null).get("uploadId").asLong();
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(PNG.length);

        adminFiles.purge(id);

        assertThat(subscriptionService.getStorageUsedBytes(email)).isZero();
        assertThat(fileRepository.findById(id)).isEmpty();
    }

    @Test
    void cleanupSkipsConcurrentRestoreAndCommitAndKeepsBothBlobs() throws Exception {
        String email = "restore@example.com";
        String token = register(email);
        UploadedFile trash = upload(token, "trashed.png", PNG, null);
        jdbcTemplate.update("UPDATE files SET deleted_at = now() - interval '31 days' WHERE id = ?", trash.id());
        JsonNode pending = beginUpload(token, "pending.png", PNG.length, null);
        long pendingId = pending.get("uploadId").asLong();
        putBlob(pending.get("writeUrl").asText(), PNG, "image/png");
        jdbcTemplate.update("UPDATE files SET upload_expires_at = now() - interval '1 day' WHERE id = ?", pendingId);

        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            fileService.restoreFile(trash.id(), email);
            fileService.commitUpload(pendingId, email);
            // Another connection still sees the old, eligible rows but must skip both locks.
            CompletableFuture.runAsync(() -> {
                cleanup.cleanupExpiredTrash();
                cleanup.cleanupExpiredUploads();
            }).orTimeout(10, TimeUnit.SECONDS).join();
        });

        cleanup.cleanupExpiredTrash();
        cleanup.cleanupExpiredUploads();
        assertThat(fileRepository.findAll()).hasSize(2).allSatisfy(file -> {
            assertThat(file.getDeletedAt()).isNull();
            assertThat(file.getStatus()).isEqualTo("ACTIVE");
            assertThat(file.getCleanupClaimedAt()).isNull();
            assertThat(blobServiceClient.getBlobContainerClient(CONTAINER_NAME)
                    .getBlobClient(file.getBlobFileName()).exists()).isTrue();
        });
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(2L * PNG.length);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TRASH", "PENDING"})
    void concurrentWorkersCannotPurgeOrReleaseTheSameFileTwice(String scenario) throws Exception {
        String email = "workers@example.com";
        String token = register(email);
        boolean pending = scenario.equals("PENDING");
        UploadedFile target;
        if (pending) {
            JsonNode reservation = beginUpload(token, "pending.png", PNG.length, null);
            putBlob(reservation.get("writeUrl").asText(), PNG, "image/png");
            target = new UploadedFile(reservation.get("uploadId").asLong(), reservation.get("blobKey").asText());
            jdbcTemplate.update("UPDATE files SET upload_expires_at = now() - interval '1 day' WHERE id = ?", target.id());
        } else {
            target = upload(token, "old.png", PNG, null);
            jdbcTemplate.update("UPDATE files SET deleted_at = now() - interval '31 days' WHERE id = ?", target.id());
        }
        UploadedFile keep = upload(token, "recent.png", PNG, null);
        fileService.deleteFile(keep.id(), email);

        CountDownLatch deleting = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        StorageService delayed = mock(StorageService.class);
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            deleting.countDown();
            assertThat(resume.await(15, TimeUnit.SECONDS)).isTrue();
            storage.delete(target.blobKey());
            return null;
        }).when(delayed).delete(target.blobKey());
        FileCleanupService worker = new FileCleanupService(fileRepository, filePurgeService, delayed, transactionManager);
        CompletableFuture<Void> first = CompletableFuture.runAsync(
                pending ? worker::cleanupExpiredUploads : worker::cleanupExpiredTrash);
        try {
            assertThat(deleting.await(10, TimeUnit.SECONDS)).isTrue();
            cleanup.cleanupExpiredTrash();
            cleanup.cleanupExpiredUploads();
            if (pending) {
                assertThatThrownBy(() -> fileService.commitUpload(target.id(), email))
                        .isInstanceOf(ApiException.class).hasMessage("File not found");
                assertThatThrownBy(() -> fileService.cancelUpload(target.id(), email))
                        .isInstanceOf(ApiException.class).hasMessage("File not found");
            } else {
                assertThatThrownBy(() -> fileService.restoreFile(target.id(), email))
                        .isInstanceOf(ApiException.class).hasMessage("File not found");
            }
            assertThatThrownBy(() -> adminFiles.purge(target.id()))
                    .isInstanceOf(ApiException.class).hasMessage("File not found");
            assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(2L * PNG.length);
            assertThat(blobServiceClient.getBlobContainerClient(CONTAINER_NAME)
                    .getBlobClient(target.blobKey()).exists()).isTrue();
        } finally {
            resume.countDown();
            first.get(10, TimeUnit.SECONDS);
        }
        assertThat(fileRepository.findById(target.id())).isEmpty();
        assertThat(fileRepository.findById(keep.id())).isPresent();
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(PNG.length);
        assertThat(blobServiceClient.getBlobContainerClient(CONTAINER_NAME)
                .getBlobClient(target.blobKey()).exists()).isFalse();
    }

    @Test
    void trashSweepRechecksScannedIdsAndContinuesPastFirstBatch() {
        String email = "batch@example.com";
        jdbcTemplate.update("""
                INSERT INTO files (user_id, blob_file_name, size, status, deleted_at)
                SELECT ?, 'trash-' || n, 0, 'ACTIVE', now() - interval '31 days'
                FROM generate_series(1, 101) AS n ORDER BY n
                """, email);
        Long restoredId = jdbcTemplate.queryForObject(
                "SELECT id FROM files WHERE blob_file_name = 'trash-2'", Long.class);
        StorageService delayed = mock(StorageService.class);
        doAnswer(call -> {
            // Both IDs have been scanned, but only the first has been claimed.
            fileService.restoreFile(restoredId, email);
            return null;
        }).when(delayed).delete("trash-1");

        new FileCleanupService(fileRepository, filePurgeService, delayed, transactionManager)
                .cleanupExpiredTrash();

        verify(delayed, never()).delete("trash-2");
        verify(delayed).delete("trash-101");
        assertThat(fileRepository.findAll()).singleElement().satisfies(file -> {
            assertThat(file.getId()).isEqualTo(restoredId);
            assertThat(file.getDeletedAt()).isNull();
            assertThat(file.getCleanupClaimedAt()).isNull();
        });
    }

    @Test
    void failedDeletionIsRetriedAfterClaimExpiresEvenIfBlobIsAlreadyGone() throws Exception {
        String email = "retry@example.com";
        String token = register(email);
        JsonNode pending = beginUpload(token, "retry.png", PNG.length, null);
        long id = pending.get("uploadId").asLong();
        String key = pending.get("blobKey").asText();
        putBlob(pending.get("writeUrl").asText(), PNG, "image/png");
        jdbcTemplate.update("UPDATE files SET upload_expires_at = now() - interval '1 day' WHERE id = ?", id);
        StorageService interrupted = mock(StorageService.class);
        doAnswer(call -> {
            storage.delete(key);
            throw new IllegalStateException("Lost storage response");
        }).when(interrupted).delete(key);

        new FileCleanupService(fileRepository, filePurgeService, interrupted, transactionManager)
                .cleanupExpiredUploads();
        cleanup.cleanupExpiredUploads();
        LocalDateTime claim = fileRepository.findById(id).orElseThrow().getCleanupClaimedAt();
        assertThat(claim).isNotNull();
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(PNG.length);
        assertThatThrownBy(() -> fileService.commitUpload(id, email)).isInstanceOf(ApiException.class);
        assertThat(blobServiceClient.getBlobContainerClient(CONTAINER_NAME).getBlobClient(key).exists()).isFalse();

        jdbcTemplate.update("UPDATE files SET cleanup_claimed_at = ? WHERE id = ?", claim.minusHours(1), id);
        cleanup.cleanupExpiredUploads();
        assertThat(fileRepository.findById(id)).isEmpty();
        assertThat(subscriptionService.getStorageUsedBytes(email)).isZero();
    }

    @Test
    void cancellingProKeepsExistingFilesReadableAndBlocksNewConsumptionAboveFreeLimits() throws Exception {
        String email = "downgrade@example.com";
        String token = register(email);
        long freeLimit = subscriptionService.getSubscription(email).getStorageLimitBytes();
        Long proId = jdbcTemplate.queryForObject("SELECT id FROM plans WHERE slug = 'PRO'", Long.class);
        billing.overridePlan(email, proId);
        UploadedFile file = upload(token, "existing.png", PNG, null);
        // Model the rest of the account's data without transferring gigabytes through Azurite.
        jdbcTemplate.update("""
                INSERT INTO files(original_file_name, blob_file_name, size, type, user_id, created_at, starred, status)
                VALUES ('other.txt', 'other', ?, 'text/plain', ?, NOW(), FALSE, 'ACTIVE')
                """, freeLimit, email);
        subscriptionService.reconcileUsedBytes();
        mockMvc.perform(post("/api/teams").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Existing\"}"))
                .andExpect(status().isCreated());

        assertThat(billing.cancelSubscription(email).getPlan()).isEqualTo("PRO");
        mockMvc.perform(get("/api/subscriptions").header("Authorization", bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.plan").value("FREE"))
                .andExpect(jsonPath("$.storageLimitBytes").value(freeLimit))
                .andExpect(jsonPath("$.storageUsedBytes").value(freeLimit + PNG.length));
        mockMvc.perform(post("/api/teams").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Extra\"}"))
                .andExpect(status().isPaymentRequired());
        mockMvc.perform(post("/api/files/upload/begin").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"rawFileName\":\"new.txt\",\"size\":1}"))
                .andExpect(status().isPaymentRequired());
        mockMvc.perform(multipart("/api/files/upload")
                        .file(new MockMultipartFile("file", "new.png", "image/png", PNG))
                        .header("Authorization", bearer(token)))
                .andExpect(status().isPaymentRequired());
        assertThat(subscriptionService.getStorageUsedBytes(email)).isEqualTo(freeLimit + PNG.length);
        MvcResult stream = mockMvc.perform(get("/api/files/{id}/stream", file.id())
                        .header("Authorization", bearer(token)))
                .andExpect(request().asyncStarted()).andReturn();
        mockMvc.perform(asyncDispatch(stream)).andExpect(status().isOk()).andExpect(content().bytes(PNG));

        billing.extendSubscription(email, 1);
        assertThat(subscriptionService.getSubscription(email).getPlan()).isEqualTo("PRO");
        beginUpload(token, "new.txt", 1, null);
    }

    @Test
    void quotaReconciliationRepairsAllSubscriptionsWithOneAggregateUpdate() throws Exception {
        jdbcTemplate.update("""
                INSERT INTO subscriptions(user_email, plan, status, plan_id, used_bytes, version)
                SELECT account.email, 'FREE', 'ACTIVE', p.id, account.used_bytes, 0
                  FROM (VALUES ('files@example.com', 999), ('empty@example.com', 777))
                       AS account(email, used_bytes)
                  JOIN plans p ON p.slug = 'FREE'
                """);
        jdbcTemplate.update("""
                INSERT INTO files(original_file_name, blob_file_name, size, type, user_id, created_at, starred, status)
                VALUES ('one.txt', 'one', 11, 'text/plain', 'files@example.com', NOW(), FALSE, 'ACTIVE'),
                       ('two.txt', 'two', 13, 'text/plain', 'files@example.com', NOW(), FALSE, 'ACTIVE')
                """);

        subscriptionService.reconcileUsedBytes();

        var daily = fileRepository.aggregateDailyUploads(
                "files@example.com", java.time.LocalDateTime.now().minusDays(1));
        assertThat(daily).hasSize(1);
        assertThat(daily.get(0).getTotalSize()).isEqualTo(24);
        assertThat(daily.get(0).getFileCount()).isEqualTo(2);
        assertThat(subscriptionRepository.findByUserEmail("files@example.com").orElseThrow().getUsedBytes())
                .isEqualTo(24);
        assertThat(subscriptionRepository.findByUserEmail("empty@example.com").orElseThrow().getUsedBytes())
                .isZero();
    }

    @Test
    void unrelatedUserCannotReadMutateOrShareAnotherUsersFile() throws Exception {
        String owner = register("owner@example.com");
        String attacker = register("attacker@example.com");
        UploadedFile uploaded = upload(owner, "private.png", PNG, null);

        assertCannotOrganize(uploaded.id(), attacker);
        mockMvc.perform(get("/api/files/{id}/stream", uploaded.id())
                        .header("Authorization", bearer(attacker)))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/files/{id}", uploaded.id())
                        .header("Authorization", bearer(attacker)))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/files/{id}/permanent", uploaded.id())
                        .header("Authorization", bearer(attacker)))
                .andExpect(status().isForbidden());
        mockMvc.perform(patch("/api/files/{id}/star", uploaded.id())
                        .header("Authorization", bearer(attacker)))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/documents/{id}/shares", uploaded.id())
                        .header("Authorization", bearer(attacker))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permission\":\"DOWNLOAD\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/files/me"))
                .andExpect(status().isUnauthorized());

        assertThat(fileRepository.findById(uploaded.id())).isPresent();
    }

    @ParameterizedTest
    @CsvSource({
            "uploader@example.com, MEMBER, ACTIVE, 200",
            "owner@example.com, OWNER, ACTIVE, 200",
            "admin@example.com, ADMIN, ACTIVE, 200",
            "admin@example.com, ADMIN, PENDING, 403",
            "member@example.com, MEMBER, ACTIVE, 403"
    })
    void renameAndMoveEnforceTeamPermissionsAndPersistOnlyAuthorizedChanges(
            String email, String role, String membership, int expectedStatus) throws Exception {
        String token = register(email);
        jdbcTemplate.update("INSERT INTO teams(id, name, owner_email) VALUES (10, 'team', 'owner@example.com')");
        jdbcTemplate.update("INSERT INTO team_members(team_id, user_email, role, status) VALUES (10, ?, ?, ?)",
                email, role, membership);
        jdbcTemplate.update("""
                INSERT INTO folders(id, name, user_id, team_id) VALUES
                (1, 'source', 'owner@example.com', 10), (2, 'destination', 'owner@example.com', 10),
                (3, 'personal', ?, NULL)
                """, email);
        jdbcTemplate.update("""
                INSERT INTO files(id, original_file_name, user_id, team_id, folder_id, status)
                VALUES (42, 'before.txt', 'uploader@example.com', 10, 1, 'ACTIVE')
                """);

        mockMvc.perform(patch("/api/files/42/name").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"after.txt\"}"))
                .andExpect(status().is(expectedStatus));
        mockMvc.perform(patch("/api/files/42/folder").param("folderId", "2").header("Authorization", bearer(token)))
                .andExpect(status().is(expectedStatus));
        mockMvc.perform(patch("/api/files/42/folder").param("folderId", "3").header("Authorization", bearer(token)))
                .andExpect(status().isForbidden());

        FileEntity stored = fileRepository.findById(42L).orElseThrow();
        assertThat(stored.getOriginalFileName()).isEqualTo(expectedStatus == 200 ? "after.txt" : "before.txt");
        assertThat(stored.getFolderId()).isEqualTo(expectedStatus == 200 ? 2L : 1L);
    }

    @Test
    void teamMemberCanReadButCannotPerformOwnerOrAdminFileActions() throws Exception {
        String owner = register("owner@example.com");
        String member = register("member@example.com");

        JsonNode team = json(mockMvc.perform(post("/api/teams")
                        .header("Authorization", bearer(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Security team\"}"))
                .andExpect(status().isCreated()).andReturn());
        long teamId = team.get("id").asLong();

        JsonNode invite = json(mockMvc.perform(post("/api/teams/{id}/members", teamId)
                        .header("Authorization", bearer(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"member@example.com\",\"role\":\"MEMBER\"}"))
                .andExpect(status().isCreated()).andReturn());
        mockMvc.perform(post("/api/teams/invites/{token}/accept", invite.get("inviteToken").asText())
                        .header("Authorization", bearer(member)))
                .andExpect(status().isNoContent());

        UploadedFile uploaded = upload(owner, "team.png", PNG, teamId);
        assertCannotOrganize(uploaded.id(), member);
        MvcResult streaming = mockMvc.perform(get("/api/files/{id}/stream", uploaded.id())
                        .header("Authorization", bearer(member)))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(streaming))
                .andExpect(status().isOk())
                .andExpect(content().bytes(PNG));

        mockMvc.perform(delete("/api/files/{id}", uploaded.id())
                        .header("Authorization", bearer(member)))
                .andExpect(status().isForbidden());
        mockMvc.perform(patch("/api/files/{id}/star", uploaded.id())
                        .header("Authorization", bearer(member)))
                .andExpect(status().isForbidden());
    }

    @Test
    void onlyOwnerCanRevokeTheSelectedShareWithoutAffectingNewerShares() throws Exception {
        String owner = register("owner@example.com");
        String other = register("other@example.com");
        long fileId = upload(owner, "shared.png", PNG, null).id();
        JsonNode older = createPublicShare(owner, fileId);
        JsonNode newer = createPublicShare(owner, fileId);
        long shareId = older.get("id").asLong();

        mockMvc.perform(delete("/api/shares/{id}", shareId))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(delete("/api/shares/{id}", shareId)
                        .header("Authorization", bearer(other)))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/documents/{id}/shares", fileId)
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isConflict());
        mockMvc.perform(get("/api/documents/{id}/shares", fileId)
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        mockMvc.perform(delete("/api/shares/{id}", shareId)
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/api/documents/{id}/shares", fileId)
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(newer.get("id").asLong()));
        mockMvc.perform(get("/public/{token}", older.get("token").asText()))
                .andExpect(status().isGone());
        mockMvc.perform(get("/public/{token}", newer.get("token").asText()))
                .andExpect(status().isOk());
    }

    private JsonNode createPublicShare(String owner, long fileId) throws Exception {
        return json(mockMvc.perform(post("/api/documents/{id}/shares", fileId)
                        .header("Authorization", bearer(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permission\":\"VIEW\"}"))
                .andExpect(status().isCreated()).andReturn());
    }

    @Test
    void viewShareDoesNotLeakCredentialsAndCannotBeDownloadedOrUsedByAnotherRecipient() throws Exception {
        String owner = register("owner@example.com");
        String recipient = register("recipient@example.com");
        String attacker = register("attacker@example.com");
        UploadedFile uploaded = upload(owner, "shared.png", PNG, null);

        JsonNode share = json(mockMvc.perform(post("/api/documents/{id}/shares", uploaded.id())
                        .header("Authorization", bearer(owner))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sharedWithEmail\":\"recipient@example.com\",\"permission\":\"VIEW\"}"))
                .andExpect(status().isCreated()).andReturn());
        long shareId = share.get("id").asLong();
        String token = share.get("token").asText();

        MvcResult recipientList = mockMvc.perform(get("/api/shares/shared-with-me")
                        .header("Authorization", bearer(recipient)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(shareId))
                .andExpect(jsonPath("$.content[0].permission").value("VIEW"))
                .andExpect(jsonPath("$.content[0].token").doesNotExist())
                .andExpect(jsonPath("$.content[0].url").doesNotExist())
                .andReturn();
        assertThat(recipientList.getResponse().getContentAsString())
                .doesNotContain(token)
                .doesNotContain("sig=");

        mockMvc.perform(get("/api/shares/shared-with-me/{id}/stream", shareId)
                        .param("download", "true")
                        .header("Authorization", bearer(recipient)))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/shares/shared-with-me/{id}/stream", shareId)
                        .header("Authorization", bearer(attacker)))
                .andExpect(status().isForbidden());

        MvcResult publicMetadata = mockMvc.perform(get("/public/{token}", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.permission").value("VIEW"))
                .andExpect(jsonPath("$.url").doesNotExist())
                .andExpect(jsonPath("$.token").doesNotExist())
                .andExpect(jsonPath("$.blobKey").doesNotExist())
                .andReturn();
        assertThat(publicMetadata.getResponse().getContentAsString())
                .doesNotContain("sig=")
                .doesNotContain(uploaded.blobKey());

        mockMvc.perform(get("/public/{token}/stream", token).param("download", "true"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/public/{token}/stream", token))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", "inline; filename=\"shared.png\""))
                .andExpect(content().bytes(PNG));

        mockMvc.perform(delete("/api/documents/{id}/shares", uploaded.id())
                        .header("Authorization", bearer(owner)))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/public/{token}", token))
                .andExpect(status().isGone());
    }

    private void assertCannotOrganize(long fileId, String token) throws Exception {
        FileEntity before = fileRepository.findById(fileId).orElseThrow();
        mockMvc.perform(patch("/api/files/{id}/name", fileId)
                        .header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"changed.png\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(patch("/api/files/{id}/folder", fileId)
                        .header("Authorization", bearer(token)))
                .andExpect(status().isForbidden());
        FileEntity after = fileRepository.findById(fileId).orElseThrow();
        assertThat(after.getOriginalFileName()).isEqualTo(before.getOriginalFileName());
        assertThat(after.getFolderId()).isEqualTo(before.getFolderId());
    }

    private String register(String email) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "name", email.substring(0, email.indexOf('@')),
                "email", email,
                "password", "Password123!"));
        JsonNode response = json(mockMvc.perform(post("/api/auth/register")
                        // Independent test clients must not exhaust one shared guest rate-limit bucket.
                        .with(request -> {
                            request.setRemoteAddr("192.0.2." + (1 + Math.floorMod(email.hashCode(), 254)));
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk()).andReturn());
        return response.get("token").asText();
    }

    private UploadedFile upload(String token, String fileName, byte[] bytes, Long teamId) throws Exception {
        JsonNode target = beginUpload(token, fileName, bytes.length, teamId);
        String contentType = fileName.endsWith(".png") ? "image/png" : "text/plain";
        putBlob(target.get("writeUrl").asText(), bytes, contentType);
        JsonNode committed = json(mockMvc.perform(post("/api/files/upload/{id}/commit",
                                target.get("uploadId").asLong())
                        .header("Authorization", bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andReturn());
        return new UploadedFile(committed.get("id").asLong(), target.get("blobKey").asText());
    }

    private JsonNode beginUpload(String token, String fileName, long size, Long teamId) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "rawFileName", fileName,
                "size", size,
                "teamId", teamId == null ? "" : teamId));
        if (teamId == null) {
            body = objectMapper.writeValueAsString(Map.of("rawFileName", fileName, "size", size));
        }
        return json(mockMvc.perform(post("/api/files/upload/begin")
                        .header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.writeUrl").isNotEmpty())
                .andReturn());
    }

    private void putBlob(String writeUrl, byte[] bytes, String contentType) throws Exception {
        HttpResponse<Void> response = httpClient.send(HttpRequest.newBuilder(URI.create(writeUrl))
                        .timeout(Duration.ofSeconds(20))
                        .header("x-ms-blob-type", "BlockBlob")
                        .header("Content-Type", contentType)
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                        .build(),
                HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(201);
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private static String azuriteConnectionString() {
        return "DefaultEndpointsProtocol=http;AccountName=" + STORAGE_ACCOUNT
                + ";AccountKey=" + STORAGE_KEY
                + ";BlobEndpoint=http://" + AZURITE.getHost() + ":" + AZURITE.getMappedPort(10000)
                + "/" + STORAGE_ACCOUNT + ";";
    }

    private record UploadedFile(long id, String blobKey) {}
}
