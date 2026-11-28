package com.pubburi.rehearsal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

import com.pubburi.pub.model.dao.UserDao;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.port=0")
@EnabledIfEnvironmentVariable(named = "PUBBURI_JPA_INTEGRATION", matches = "1")
class JpaAccountIntegrationTests extends JpaAccountTestSupport {
    @MockitoSpyBean UserDao accounts;

    @Test void adminMemberPageKeepsOneSnapshotWhenTheReadMemberIsDeleted() throws Exception {
        var sql = control();
        var reader = loggedIn("ADMIN");
        var writer = loggedIn("ADMIN");
        String id = accountId();
        var memberRead = new CountDownLatch(1);
        var continuePage = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        Future<Reply> reading = null;
        try {
            assertEquals(201, request(client(), "POST", "/api/users", registration(id)).status());
            int offset = sql.queryForObject("SELECT count(*) FROM pubburi.t_user WHERE id < ?", Integer.class, id);
            int page = offset + 1;
            String route = "/api/admin/users?page=" + page + "&size=1";
            var before = request(reader, "GET", route, null);
            assertEquals(200, before.status());
            assertTrue(id.equals(before.body().at("/data/items/0/id").textValue()));
            publicUser(before.body().at("/data/items/0"));
            int total = before.body().at("/data/total").intValue();

            doAnswer(invocation -> {
                Object items = invocation.callRealMethod();
                memberRead.countDown();
                assertTrue(continuePage.await(5, TimeUnit.SECONDS), "Member page read was not released");
                return items;
            }).when(accounts).selectPaged(1, offset);

            reading = worker.submit(() -> request(reader, "GET", route, null));
            assertTrue(memberRead.await(5, TimeUnit.SECONDS));
            assertEquals(200, request(writer, "DELETE", "/api/admin/users/" + id, null).status());
            assertEquals(0, sql.queryForObject("SELECT count(*) FROM pubburi.t_user WHERE id=?", Integer.class, id));
            continuePage.countDown();

            var during = reading.get(5, TimeUnit.SECONDS);
            assertEquals(200, during.status());
            assertEquals(total, during.body().at("/data/total").intValue(), "Member page items and total mixed two snapshots");
            assertTrue(before.body().equals(during.body()));
            reset(accounts);

            var after = request(reader, "GET", route, null);
            assertEquals(200, after.status());
            int remaining = total - 1;
            assertEquals(remaining, after.body().at("/data/total").intValue());
            assertEquals(remaining, after.body().at("/data/totalPages").intValue());
            assertEquals(page < remaining, after.body().at("/data/hasNext").booleanValue());
            assertEquals(page <= remaining ? 1 : 0, after.body().at("/data/items").size());
            assertFalse(id.equals(after.body().at("/data/items/0/id").textValue()));
        } finally {
            continuePage.countDown();
            try {
                if (reading != null) reading.get(10, TimeUnit.SECONDS);
            } finally {
                worker.shutdownNow();
                try {
                    assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS));
                } finally {
                    reset(accounts);
                    clean(sql, id, null, List.of());
                }
            }
        }
    }

    @Test void profileKeepsOneSnapshotWhenAnOrdinaryOrderCommitsBetweenItsDataReads() throws Exception {
        var sql = control();
        var admin = loggedIn("ADMIN");
        String id = join();
        int product = create(admin, ownName());
        var memberRead = new CountDownLatch(1);
        var continueProfile = new CountDownLatch(1);
        var firstRead = new AtomicBoolean(true);
        var worker = Executors.newSingleThreadExecutor();
        Future<Reply> reading = null;
        try {
            var viewer = login(id, password);
            var buyer = login(id, password);
            var beforeReply = profile(viewer, id);
            assertEquals(200, beforeReply.status());
            var before = beforeReply.body();
            assertEquals(0, before.at("/data/user/stamps").intValue());
            assertTrue(before.at("/data/orders").isEmpty());

            doAnswer(invocation -> {
                Object member = invocation.callRealMethod();
                if (firstRead.compareAndSet(true, false)) {
                    memberRead.countDown();
                    if (!continueProfile.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Profile data read was not released");
                    }
                }
                return member;
            }).when(accounts).selectById(id);

            reading = worker.submit(() -> profile(viewer, id));
            assertTrue(memberRead.await(5, TimeUnit.SECONDS));
            var created = request(buyer, "POST", "/api/orders",
                Map.of("details", List.of(Map.of("productId", product, "quantity", 3))));
            assertEquals(201, created.status());
            var order = created.body().path("data");
            int orderId = order.path("oId").intValue();
            assertEquals(3600, order.path("totalPrice").intValue());
            assertEquals(3, order.at("/details/0/quantity").intValue());
            assertEquals(3, sql.queryForObject("SELECT stamps FROM pubburi.t_user WHERE id=?", Integer.class, id));
            assertEquals(3, sql.queryForObject("SELECT quantity FROM pubburi.t_stamp WHERE order_id=?", Integer.class, orderId));
            var committedAccount = accountState(sql, id);
            var committedProduct = state(sql, product);

            continueProfile.countDown();
            var observed = reading.get(10, TimeUnit.SECONDS);
            assertEquals(200, observed.status());
            assertTrue(before.equals(observed.body()), "A single profile response mixed two transaction snapshots");

            var after = profile(viewer, id);
            assertEquals(200, after.status());
            var latest = after.body().path("data");
            assertEquals(3, latest.at("/user/stamps").intValue());
            assertEquals(1, latest.path("orders").size());
            assertEquals(order, latest.path("orders").get(0));
            assertEquals(json.valueToTree(Map.of("img", "seeds.png", "step", 1, "stepMax", 10, "to", 8, "title", "씨앗")),
                latest.path("grade"));
            assertTrue(committedAccount.equals(accountState(sql, id)), "Profile reads changed the account or its ledger");
            assertTrue(committedProduct.equals(state(sql, product)), "Profile reads changed the product or search event state");
        } finally {
            continueProfile.countDown();
            try {
                if (reading != null) reading.get(10, TimeUnit.SECONDS);
            } finally {
                worker.shutdownNow();
                try {
                    assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS));
                } finally {
                    reset(accounts);
                    clean(sql, id, product, List.of());
                }
            }
        }
    }

    @Test void registrationUsesRealInsertOnlyRepositoryAndNeverExposesCredentialsOrAcceptsRole() throws Exception {
        var sql = control(); String id = accountId(); var guest = client();
        try {
            assertTrue(request(guest, "GET", "/api/users/id-available?id=" + id, null).body().path("data").path("available").booleanValue());
            assertEquals(400, request(guest, "POST", "/api/users", Map.of("id", id, "name", " ", "pass", "abc")).status());
            var body = new HashMap<>(registration(id)); body.put("role", "ADMIN"); body.put("stamps", 999);
            assertEquals(201, request(guest, "POST", "/api/users", body).status());
            var stored = sql.queryForMap("SELECT password_hash,auth_epoch,role,stamps FROM pubburi.t_user WHERE id=?", id);
            assertTrue(((String) stored.get("password_hash")).startsWith("$2")); assertNotNull(stored.get("auth_epoch"));
            assertEquals("USER", stored.get("role")); assertEquals(0, stored.get("stamps"));
            assertEquals(400, request(guest, "POST", "/api/users", registration(id.toUpperCase(Locale.ROOT))).status());
            assertEquals(stored, sql.queryForMap("SELECT password_hash,auth_epoch,role,stamps FROM pubburi.t_user WHERE id=?", id));
            assertFalse(request(guest, "GET", "/api/users/id-available?id=" + id.toUpperCase(Locale.ROOT), null).body().path("data").path("available").booleanValue());
            var owner = login(id, password); var me = request(owner, "GET", "/api/auth/me", null);
            publicUser(me.body().path("data")); assertEquals(id, me.body().path("data").path("id").textValue());
            assertEquals(401, profile(guest, id).status());
            var response = profile(owner, id); assertEquals(200, response.status());
            assertEquals(Set.of("user", "orders", "grade"), keys(response.body().path("data"))); publicUser(response.body().path("data").path("user"));
            assertEquals(0, response.body().path("data").path("orders").size());
            assertEquals(200, request(owner, "POST", "/api/auth/logout", null).status()); assertEquals(401, profile(owner, id).status());
        } finally { clean(sql, id, null, List.of()); }
    }

    @Test void registrationRejectsSlashIdentifiersWithoutChangingExistingAccountAuthentication() throws Exception {
        var sql = control();
        var guest = client();
        String prefix = accountId();
        String blockedId = prefix + "/member";
        String normalId = prefix + ".한글-회원";
        String availability = "/api/users/id-available?id=";
        String normalPath = URLEncoder.encode(normalId, StandardCharsets.UTF_8);
        try {
            var checked = request(guest, "GET", availability + URLEncoder.encode(blockedId, StandardCharsets.UTF_8), null);
            var rejected = request(guest, "POST", "/api/users", registration(blockedId));
            for (var response : List.of(checked, rejected)) {
                assertEquals(400, response.status());
                assertTrue(response.body().path("data").isNull());
                assertEquals("VALIDATION_FAILED", response.body().at("/error/code").textValue());
                var field = response.body().at("/error/fields/id");
                assertTrue(field.isTextual());
                assertFalse(field.textValue().isBlank());
            }
            assertEquals(0, sql.queryForObject("SELECT count(*) FROM pubburi.t_user WHERE id=?", Integer.class, blockedId));
            assertEquals(401, request(guest, "POST", "/api/auth/login", Map.of("id", blockedId, "pass", password)).status());

            assertEquals(201, request(guest, "POST", "/api/users", registration(normalId)).status());
            var owner = login(normalId, password);
            var profile = profile(owner, normalPath);
            assertEquals(200, profile.status());
            assertEquals(normalId, profile.body().at("/data/user/id").textValue());
            assertEquals(200, request(owner, "GET", "/api/users/" + normalPath + "/orders", null).status());
            var duplicate = request(guest, "GET", availability + normalPath, null);
            assertEquals(200, duplicate.status());
            assertFalse(duplicate.body().at("/data/available").asBoolean(true));

            String legacyHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(password.getBytes(StandardCharsets.UTF_8)));
            assertEquals(1, sql.update("INSERT INTO pubburi.t_user(id,name,password_hash,role,auth_epoch) VALUES(?,?,?,'USER',?)",
                    blockedId, "Authored imported account", legacyHash, UUID.randomUUID()));
            var existing = login(blockedId, password);
            var session = request(existing, "GET", "/api/auth/me", null);
            assertEquals(200, session.status());
            assertEquals(blockedId, session.body().at("/data/id").textValue());
        } finally {
            sql.update("DELETE FROM pubburi.t_user WHERE id IN (?,?)", blockedId, normalId);
        }
    }

    @Test void profileUsesLatestGradeAndTenOrderedSnapshotsWithExistingOwnerBoundaries() throws Exception {
        var sql = control(); var admin = loggedIn("ADMIN"); String id = join(); int product = create(admin, ownName()); var ids = new ArrayList<Integer>();
        try {
            var owner = login(id, password);
            for (int quantity = 1; quantity <= 12; quantity++) {
                int order = sql.queryForObject("INSERT INTO pubburi.t_order(user_id,order_type,total_price,price_basis) VALUES(?,'TAKEOUT',?,'ORDER_SNAPSHOT') RETURNING o_id", Integer.class, id, quantity * 1200); ids.add(order);
                sql.update("INSERT INTO pubburi.t_order_detail(order_id,product_id,quantity,product_name,product_type,product_img,unit_price,sum_price) VALUES(?,?,?,'Authored historical name','증류주','authored.png',1200,?)", order, product, quantity, quantity * 1200);
            }
            assertEquals(200, request(admin, "PUT", "/api/admin/users/" + id, Map.of("stamps", 51)).status());
            assertEquals(200, request(admin, "DELETE", "/api/admin/products/" + product, null).status());
            var response = profile(owner, id); assertEquals(200, response.status()); var data = response.body().path("data");
            assertEquals(51, data.path("user").path("stamps").intValue()); publicUser(data.path("user"));
            assertEquals(json.valueToTree(Map.of("img", "flower.png", "step", 1, "stepMax", 15, "to", 15, "title", "꽃")), data.path("grade"));
            assertEquals(10, data.path("orders").size());
            for (int i = 0; i < 10; i++) {
                var order = data.path("orders").get(i); assertEquals(ids.get(11 - i).intValue(), order.path("oId").intValue());
                assertEquals((12 - i) * 1200, order.path("totalPrice").intValue());
                assertEquals("Authored historical name", order.path("details").get(0).path("name").textValue());
                assertTrue(order.path("details").get(0).path("productId").isNull());
            }
            assertEquals(403, profile(loggedIn("USER"), id).status()); assertEquals(200, profile(admin, id).status());
            assertEquals(404, profile(admin, accountId()).status()); assertEquals(403, profile(owner, required("PUBBURI_JPA_ADMIN_ID")).status());
            var page = request(admin, "GET", "/api/admin/users?size=100", null); assertEquals(200, page.status());
            assertEquals(Set.of("items", "page", "size", "total", "totalPages", "hasNext"), keys(page.body().path("data")));
            page.body().path("data").path("items").forEach(this::publicUser);
            assertEquals(403, request(owner, "GET", "/api/admin/users", null).status());
        } finally { clean(sql, id, product, ids); }
    }

    @Test void adminPartialUpdatesPreserveOmittedCredentialsAndCurrentRoleRevokesOldPrivileges() throws Exception {
        var sql = control(); var admin = loggedIn("ADMIN"); String id = join();
        try {
            var owner = login(id, password); var before = sql.queryForMap("SELECT password_hash,auth_epoch FROM pubburi.t_user WHERE id=?", id);
            assertEquals(403, request(owner, "PUT", "/api/admin/users/" + id, Map.of("name", "forbidden")).status());
            assertEquals(200, request(admin, "PUT", "/api/admin/users/" + id, Map.of("name", "Authored renamed", "stamps", 77)).status());
            assertEquals(before, sql.queryForMap("SELECT password_hash,auth_epoch FROM pubburi.t_user WHERE id=?", id));
            var latest = request(owner, "GET", "/api/auth/me", null).body().path("data"); assertEquals("Authored renamed", latest.path("name").textValue()); assertEquals(77, latest.path("stamps").intValue());
            assertEquals(200, request(admin, "PUT", "/api/admin/users/" + id, Map.of("role", "ADMIN")).status());
            assertEquals(200, request(owner, "GET", "/api/admin/users", null).status());
            assertEquals(200, request(admin, "PUT", "/api/admin/users/" + id, Map.of("role", "USER")).status());
            assertEquals(403, request(owner, "GET", "/api/admin/users", null).status());
            assertEquals(200, request(owner, "GET", "/api/auth/me", null).status());
            var unchanged = accountState(sql, id);
            assertEquals(400, request(admin, "PUT", "/api/admin/users/" + id, Map.of("stamps", -1)).status()); assertEquals(unchanged, accountState(sql, id));
            assertEquals(404, request(admin, "PUT", "/api/admin/users/" + accountId(), Map.of("name", "missing")).status());
        } finally { clean(sql, id, null, List.of()); }
    }

    @Test void adminNamesRejectBlankWholeUpdatesAndKeepNullablePartialChanges() throws Exception {
        var sql = control(); var admin = loggedIn("ADMIN"); String id = join();
        int product = create(admin, ownName()); String path = "/api/admin/users/" + id;
        try {
            var owner = login(id, password); children(sql, id, product);
            var before = accountState(sql, id);
            var credentials = sql.queryForMap("SELECT password_hash,auth_epoch,role FROM pubburi.t_user WHERE id=?", id);
            var administrator = sql.queryForMap("SELECT * FROM pubburi.t_user WHERE id=?", required("PUBBURI_JPA_ADMIN_ID"));
            assertEquals(401, request(client(), "PUT", path, Map.of("name", "forbidden", "stamps", 99)).status());
            assertEquals(403, request(owner, "PUT", path, Map.of("name", "forbidden", "stamps", 99)).status());
            for (String blank : List.of("", " \t\r\n", "\u3000", "\u00A0", "\u0085", "\u2007\u202F",
                    "\u2028\u2029", "\u001C", "\uFEFF", "\uFEFF\u3000\u00A0\t\n")) {
                var refused = request(admin, "PUT", path, Map.of("name", blank,
                    "pass", "Authored-rejected-replacement-42", "role", "ADMIN", "stamps", 99));
                assertEquals(400, refused.status());
                assertEquals("VALIDATION_FAILED", refused.body().at("/error/code").textValue());
                assertTrue(refused.body().at("/error/fields").has("name"));
                assertEquals(before, accountState(sql, id));
            }
            assertEquals(200, request(owner, "GET", "/api/auth/me", null).status());
            assertEquals(401, request(client(), "POST", "/api/auth/login",
                Map.of("id", id, "pass", "Authored-rejected-replacement-42")).status());
            assertEquals(200, profile(login(id, password), id).status());

            String literal = " \uFEFF검증 회원\n! \u00A0";
            assertEquals(200, request(admin, "PUT", path, Map.of("name", literal, "stamps", 7)).status());
            assertEquals(literal, sql.queryForObject("SELECT name FROM pubburi.t_user WHERE id=?", String.class, id));
            assertEquals(literal, request(owner, "GET", "/api/auth/me", null).body().at("/data/name").textValue());
            String maximum = "가".repeat(100);
            assertEquals(200, request(admin, "PUT", path, Map.of("name", maximum)).status());
            var nullable = new HashMap<String, Object>(); nullable.put("name", null); nullable.put("stamps", 8);
            assertEquals(200, request(admin, "PUT", path, nullable).status());
            assertEquals(200, request(admin, "PUT", path, Map.of("stamps", 9)).status());
            var current = request(owner, "GET", "/api/auth/me", null);
            assertEquals(200, current.status()); assertEquals(maximum, current.body().at("/data/name").textValue());
            assertEquals(9, current.body().at("/data/stamps").intValue());
            assertEquals(credentials, sql.queryForMap("SELECT password_hash,auth_epoch,role FROM pubburi.t_user WHERE id=?", id));
            var after = accountState(sql, id);
            for (String child : List.of("orders", "details", "stamps", "preference", "values", "favorites"))
                assertEquals(before.get(child), after.get(child));
            assertEquals(administrator, sql.queryForMap("SELECT * FROM pubburi.t_user WHERE id=?", required("PUBBURI_JPA_ADMIN_ID")));
        } finally { clean(sql, id, product, List.of()); }
    }

    @Test void selfPasswordRotationKeepsOnlyTheUpdatingAdminSessionAndRejectsSelfDestruction() throws Exception {
        var sql = control(); var root = loggedIn("ADMIN"); String id = join(); String fresh = "Authored-fresh-password-84";
        try {
            assertEquals(200, request(root, "PUT", "/api/admin/users/" + id, Map.of("role", "ADMIN")).status());
            var self = login(id, password); var other = login(id, password);
            Object epoch = sql.queryForObject("SELECT auth_epoch FROM pubburi.t_user WHERE id=?", Object.class, id);
            assertEquals(409, request(self, "PUT", "/api/admin/users/" + id, Map.of("role", "USER")).status());
            assertEquals(409, request(self, "DELETE", "/api/admin/users/" + id, null).status());
            assertEquals(200, request(self, "PUT", "/api/admin/users/" + id, Map.of("pass", fresh, "name", "Authored retained admin")).status());
            assertNotEquals(epoch, sql.queryForObject("SELECT auth_epoch FROM pubburi.t_user WHERE id=?", Object.class, id));
            var current = request(self, "GET", "/api/auth/me", null); assertEquals(200, current.status()); publicUser(current.body().path("data"));
            assertEquals("Authored retained admin", current.body().path("data").path("name").textValue());
            assertEquals(401, request(other, "GET", "/api/auth/me", null).status());
            assertEquals(401, request(client(), "POST", "/api/auth/login", Map.of("id", id, "pass", password)).status());
            assertEquals(200, profile(login(id, fresh), id).status());
        } finally { clean(sql, id, null, List.of()); }
    }

    @Test void deletingAndRejoiningAnIdClearsPrivateChildrenButPreservesOldOrderSnapshots() throws Exception {
        var sql = control(); var admin = loggedIn("ADMIN"); String id = join(); int product = create(admin, ownName()); var ids = new ArrayList<Integer>();
        try {
            var owner = login(id, password); var dormant = login(id, password);
            var created = request(owner, "POST", "/api/orders", Map.of("orderTable", "authored note", "details", List.of(Map.of("productId", product, "quantity", 2))));
            assertEquals(201, created.status()); int order = created.body().path("data").path("oId").intValue(); ids.add(order); children(sql, id, product);
            assertEquals(403, request(owner, "DELETE", "/api/admin/users/" + id, null).status());
            assertEquals(200, request(admin, "DELETE", "/api/admin/users/" + id, null).status());
            assertEquals(404, request(admin, "DELETE", "/api/admin/users/" + id, null).status());
            var history = sql.queryForMap("SELECT user_id,order_table,total_price FROM pubburi.t_order WHERE o_id=?", order);
            assertNull(history.get("user_id")); assertNull(history.get("order_table")); assertEquals(2400, history.get("total_price"));
            assertEquals(1, sql.queryForObject("SELECT count(*) FROM pubburi.t_order_detail WHERE order_id=?", Integer.class, order));
            for (String table : List.of("t_stamp", "t_user_preference", "t_user_preference_value", "t_user_favorite")) assertEquals(0, sql.queryForObject("SELECT count(*) FROM pubburi." + table + " WHERE user_id=?", Integer.class, id));
            assertEquals(201, request(client(), "POST", "/api/users", registration(id)).status());
            assertEquals(401, profile(dormant, id).status());
            var replacement = login(id, password); assertEquals(0, profile(replacement, id).body().path("data").path("orders").size());
            assertEquals(403, request(replacement, "GET", "/api/orders/" + order, null).status());
            assertEquals(200, request(admin, "GET", "/api/orders/" + order, null).status());
        } finally { clean(sql, id, product, ids); }
    }

    @Test void concurrentPartialChangesAndOrdersDoNotRestoreOmittedStampOrCredentialState() throws Exception {
        var sql = control(); var admin = loggedIn("ADMIN"); String id = join(); int product = create(admin, ownName()); var executor = Executors.newFixedThreadPool(2);
        try {
            var owner = login(id, password); var secondAdmin = loggedIn("ADMIN");
            var before = sql.queryForMap("SELECT password_hash,auth_epoch,role FROM pubburi.t_user WHERE id=?", id);
            var start = new CountDownLatch(1);
            var name = executor.submit(() -> { start.await(); return request(admin, "PUT", "/api/admin/users/" + id, Map.of("name", "Authored simultaneous name")); });
            var stamps = executor.submit(() -> { start.await(); return request(secondAdmin, "PUT", "/api/admin/users/" + id, Map.of("stamps", 30)); });
            start.countDown(); assertEquals(200, name.get(12, TimeUnit.SECONDS).status()); assertEquals(200, stamps.get(12, TimeUnit.SECONDS).status());
            assertEquals("Authored simultaneous name", profile(owner, id).body().path("data").path("user").path("name").textValue());
            assertEquals(30, sql.queryForObject("SELECT stamps FROM pubburi.t_user WHERE id=?", Integer.class, id));
            var next = new CountDownLatch(1);
            var edit = executor.submit(() -> { next.await(); return request(admin, "PUT", "/api/admin/users/" + id, Map.of("name", "Authored ordered name")); });
            var order = executor.submit(() -> { next.await(); return request(owner, "POST", "/api/orders", Map.of("details", List.of(Map.of("productId", product, "quantity", 2)))); });
            next.countDown(); assertEquals(200, edit.get(12, TimeUnit.SECONDS).status()); assertEquals(201, order.get(12, TimeUnit.SECONDS).status());
            assertEquals(32, sql.queryForObject("SELECT stamps FROM pubburi.t_user WHERE id=?", Integer.class, id));
            assertEquals("Authored ordered name", profile(owner, id).body().path("data").path("user").path("name").textValue());
            assertEquals(before, sql.queryForMap("SELECT password_hash,auth_epoch,role FROM pubburi.t_user WHERE id=?", id));
        } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS)); clean(sql, id, product, List.of()); }
    }
}
