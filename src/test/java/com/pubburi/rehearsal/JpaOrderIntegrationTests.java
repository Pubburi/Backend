package com.pubburi.rehearsal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pubburi.pub.model.dao.OrderDao;
import com.pubburi.pub.model.dto.Order;
import com.pubburi.pub.model.dto.OrderDetail;
import com.pubburi.pub.model.service.OrderService;
import jakarta.persistence.EntityManagerFactory;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.port=0")
@EnabledIfEnvironmentVariable(named = "PUBBURI_JPA_INTEGRATION", matches = "1")
class JpaOrderIntegrationTests extends JpaOrderTestSupport {
    @MockitoSpyBean OrderDao orders;
    @Autowired OrderService service;
    @Autowired EntityManagerFactory entities;
    @Autowired PlatformTransactionManager transactions;

    @Test void nonIntegerOrderItemsAreRejectedBeforeAnyTransactionWrites() throws Exception {
        var sql = control();
        var admin = loggedIn("ADMIN");
        String user = addUser();
        int product = create(admin, ownName());
        var buyer = loginUser(user);
        String sequenceSql = """
            SELECT 'order' AS sequence_name, last_value, is_called FROM pubburi.t_order_o_id_seq
            UNION ALL SELECT 'detail', last_value, is_called FROM pubburi.t_order_detail_d_id_seq
            UNION ALL SELECT 'stamp', last_value, is_called FROM pubburi.t_stamp_id_seq
            UNION ALL SELECT 'event', last_value, is_called FROM pubburi.t_product_search_outbox_event_id_seq
            ORDER BY sequence_name
            """;
        try {
            var before = orderState(sql, user, product);
            var sequences = sql.queryForList(sequenceSql);
            var invalidDetails = List.of(
                Map.of("productId", product, "quantity", 1.5),
                Map.of("productId", product, "quantity", "1"),
                Map.of("productId", product + 0.5, "quantity", 1),
                Map.of("productId", Integer.toString(product), "quantity", 1)
            );
            for (var detail : invalidDetails) {
                var rejected = request(buyer, "POST", "/api/orders", Map.of("details", List.of(detail)));
                assertEquals(400, rejected.status());
                assertEquals("VALIDATION_FAILED", rejected.body().path("error").path("code").textValue());
                assertEquals(before, orderState(sql, user, product));
                assertEquals(sequences, sql.queryForList(sequenceSql));
            }

            var created = request(buyer, "POST", "/api/orders", order(product, 1));
            assertEquals(201, created.status());
            var receipt = created.body().path("data");
            int order = receipt.path("oId").intValue();
            assertEquals(1200, receipt.path("totalPrice").intValue());
            assertEquals("ORDER_SNAPSHOT", receipt.path("priceBasis").textValue());
            assertEquals(1, receipt.path("details").size());
            assertEquals(1, receipt.path("details").get(0).path("quantity").intValue());
            assertEquals(1200, receipt.path("details").get(0).path("unitPrice").intValue());
            assertEquals(receipt, request(buyer, "GET", "/api/orders/" + order, null).body().path("data"));
            assertEquals(1, sql.queryForObject("SELECT stamps FROM pubburi.t_user WHERE id=?", Integer.class, user));
            assertEquals(1, sql.queryForObject("SELECT quantity FROM pubburi.t_stamp WHERE order_id=?", Integer.class, order));
            assertEquals(1, sql.queryForObject("SELECT order_count FROM pubburi.t_product WHERE id=?", Integer.class, product));
            var emitted = events(sql, product);
            assertEquals(2, emitted.size());
            assertEquals("PENDING", emitted.get(1).get("status"));
            assertEquals(1, json.readTree((String) emitted.get(1).get("payload")).path("document").path("orderCount").intValue());
        } finally {
            clean(sql, user, product);
        }
    }

    @Test void existingHttpCreatesNormalizedSnapshotsAndRetainsHistoryAfterProductAndUserDeletion() throws Exception {
        var sql = control(); var admin = loggedIn("ADMIN"); String user = addUser(); int product = create(admin, ownName());
        var buyer = loginUser(user); int id = 0;
        try {
            var body = Map.of("details", List.of(Map.of("productId", product, "quantity", 1), Map.of("productId", product, "quantity", 2)));
            assertEquals(401, request(client(), "POST", "/api/orders", body).status());
            assertEquals(403, request(loggedIn("USER"), "POST", "/api/orders", Map.of("userId", user, "details", body.get("details"))).status());
            var created = request(buyer, "POST", "/api/orders", body); assertEquals(201, created.status(), created.body().toString());
            var value = created.body().path("data"); id = value.path("oId").intValue();
            assertEquals(Set.of("oId", "userId", "orderType", "orderTable", "completed", "orderTime", "details", "totalPrice", "priceBasis"), keys(value));
            assertEquals("TAKEOUT", value.path("orderType").textValue()); assertEquals("N", value.path("completed").textValue());
            assertEquals("ORDER_SNAPSHOT", value.path("priceBasis").textValue()); assertEquals(3600, value.path("totalPrice").intValue());
            assertFalse(value.path("orderTime").isNull()); assertEquals(1, value.path("details").size());
            assertEquals(3, value.path("details").get(0).path("quantity").intValue());
            assertEquals(1200, value.path("details").get(0).path("unitPrice").intValue());
            assertEquals(3, sql.queryForObject("SELECT stamps FROM pubburi.t_user WHERE id=?", Integer.class, user));
            assertEquals(3, sql.queryForObject("SELECT quantity FROM pubburi.t_stamp WHERE order_id=?", Integer.class, id));
            assertEquals(3, sql.queryForObject("SELECT order_count FROM pubburi.t_product WHERE id=?", Integer.class, product));
            assertEquals(2, events(sql, product).size()); assertEquals("PENDING", events(sql, product).get(1).get("status"));
            assertEquals(3, json.readTree((String) events(sql, product).get(1).get("payload")).path("document").path("orderCount").intValue());
            assertEquals(403, request(loggedIn("USER"), "GET", "/api/orders/" + id, null).status());
            assertEquals(403, request(buyer, "GET", "/api/admin/orders", null).status());
            assertEquals(403, request(buyer, "PATCH", "/api/admin/orders/" + id + "/complete", null).status());
            assertEquals(200, request(admin, "PUT", "/api/admin/products/" + product, product(ownName(), 9900)).status());
            assertEquals(value, request(buyer, "GET", "/api/orders/" + id, null).body().path("data"));
            assertEquals(200, request(admin, "DELETE", "/api/admin/products/" + product, null).status());
            var deletedProduct = request(buyer, "GET", "/api/orders/" + id, null).body().path("data");
            assertTrue(deletedProduct.path("details").get(0).path("productId").isNull());
            assertEquals(3600, deletedProduct.path("totalPrice").intValue());
            assertEquals(value.path("details").get(0).path("name"), deletedProduct.path("details").get(0).path("name"));
            assertEquals(1, users.removeUser(user));
            assertEquals(401, request(buyer, "GET", "/api/orders/" + id, null).status());
            var orphan = request(admin, "GET", "/api/orders/" + id, null).body().path("data");
            assertTrue(orphan.path("userId").isNull()); assertTrue(orphan.path("orderTable").isNull());
            assertEquals(3600, orphan.path("totalPrice").intValue());
            assertEquals(1, users.addUser(new com.pubburi.pub.model.dto.User(user, "Authored replacement", password, 0, "USER")));
            assertEquals(403, request(loginUser(user), "GET", "/api/orders/" + id, null).status());
            assertEquals(0, request(loginUser(user), "GET", "/api/users/" + user + "/orders", null).body().path("data").path("total").intValue());
            assertEquals(200, request(admin, "DELETE", "/api/admin/orders/" + id, null).status()); id = 0;
        } finally {
            if (id != 0) sql.update("DELETE FROM pubburi.t_order WHERE o_id=?", id);
            clean(sql, user, product);
        }
    }

    @Test void pageUsesOneBatchForDetailsAndCompletionDeletionPreserveLegacyEffects() throws Exception {
        var sql = control(); var admin = loggedIn("ADMIN"); String user = addUser(); int product = create(admin, ownName()); var buyer = loginUser(user);
        try {
            int first = request(buyer, "POST", "/api/orders", order(product, 1)).body().path("data").path("oId").intValue();
            var secondReply = request(buyer, "POST", "/api/orders", order(product, 2)); assertEquals(201, secondReply.status());
            int second = secondReply.body().path("data").path("oId").intValue();
            var stats = entities.unwrap(SessionFactoryImplementor.class).getStatistics(); boolean enabled = stats.isStatisticsEnabled(); stats.setStatisticsEnabled(true);
            long before = stats.getPrepareStatementCount();
            com.pubburi.pub.controller.api.PageResponse<com.pubburi.pub.model.dto.OrderInfo> page;
            try {
                page = service.getOrdersByUserId(user, com.pubburi.pub.controller.api.PageCriteria.of(1, 10, 10));
                assertEquals(3, stats.getPrepareStatementCount() - before); // page + one IN query + count
            } finally { stats.setStatisticsEnabled(enabled); }
            assertEquals(List.of(second, first), page.items().stream().map(o -> o.getoId()).toList());
            assertTrue(page.items().stream().allMatch(o -> o.getDetails().size() == 1));
            var http = request(buyer, "GET", "/api/users/" + user + "/orders?size=1", null).body().path("data");
            assertEquals(2, http.path("total").intValue()); assertEquals(second, http.path("items").get(0).path("oId").intValue());
            assertEquals(200, request(admin, "GET", "/api/admin/orders?size=1", null).status());
            assertEquals(200, request(admin, "PATCH", "/api/admin/orders/" + second + "/complete", null).status());
            assertEquals("Y", request(buyer, "GET", "/api/orders/" + second, null).body().path("data").path("completed").textValue());
            assertEquals(200, request(admin, "DELETE", "/api/admin/orders/" + second, null).status());
            assertEquals(404, request(buyer, "GET", "/api/orders/" + second, null).status());
            assertEquals(404, request(admin, "DELETE", "/api/admin/orders/" + second, null).status());
            assertEquals(0, sql.queryForObject("SELECT count(*) FROM pubburi.t_order_detail WHERE order_id=?", Integer.class, second));
            assertEquals(0, sql.queryForObject("SELECT count(*) FROM pubburi.t_stamp WHERE order_id=?", Integer.class, second));
            assertEquals(3, sql.queryForObject("SELECT stamps FROM pubburi.t_user WHERE id=?", Integer.class, user));
            assertEquals(3, sql.queryForObject("SELECT order_count FROM pubburi.t_product WHERE id=?", Integer.class, product));
        } finally { clean(sql, user, product); }
    }

    @Test void orderReceiptsUseOneCanonicalOwnerWithoutRewritingTheOriginalForeignKey() throws Exception {
        var sql = control();
        var admin = loggedIn("ADMIN");
        String user = addUser();
        String alias = user.toUpperCase(Locale.ROOT);
        int product = create(admin, ownName());
        var buyer = loginUser(user);
        var createdIds = new ArrayList<Integer>();
        try {
            var initialPage = request(admin, "GET", "/api/admin/orders?size=2", null);
            assertEquals(200, initialPage.status());
            int initialTotal = initialPage.body().at("/data/total").intValue();
            var normalReply = request(buyer, "POST", "/api/orders", order(product, 1));
            assertEquals(201, normalReply.status());
            var normal = normalReply.body().path("data");
            createdIds.add(normal.path("oId").intValue());
            var onBehalf = new HashMap<>(order(product, 2));
            onBehalf.put("userId", alias);
            var aliasedReply = request(admin, "POST", "/api/orders", onBehalf);
            assertEquals(201, aliasedReply.status());
            var receipt = aliasedReply.body().path("data");
            int id = receipt.path("oId").intValue();
            createdIds.add(id);
            assertEquals(user, receipt.path("userId").textValue());
            assertEquals(alias, sql.queryForObject("SELECT user_id FROM pubburi.t_order WHERE o_id=?", String.class, id));

            var before = orderState(sql, user, product);
            var detail = request(buyer, "GET", "/api/orders/" + id, null);
            assertEquals(200, detail.status());
            assertEquals(receipt, detail.body().path("data"));
            var expectedPage = json.valueToTree(List.of(receipt, normal));
            var memberPage = request(buyer, "GET", "/api/users/" + user + "/orders?size=2", null);
            assertEquals(200, memberPage.status());
            assertEquals(expectedPage, memberPage.body().at("/data/items"));
            assertEquals(2, memberPage.body().at("/data/total").intValue());
            var profile = request(buyer, "GET", "/api/users/" + user + "/profile", null);
            assertEquals(200, profile.status());
            assertEquals(user, profile.body().at("/data/user/id").textValue());
            assertEquals(expectedPage, profile.body().at("/data/orders"));
            var adminPage = request(admin, "GET", "/api/admin/orders?size=2", null);
            assertEquals(200, adminPage.status());
            assertEquals(expectedPage, adminPage.body().at("/data/items"));
            assertEquals(initialTotal + 2, adminPage.body().at("/data/total").intValue());
            var adminSecondPage = request(admin, "GET", "/api/admin/orders?page=2&size=1", null);
            assertEquals(200, adminSecondPage.status());
            assertEquals(normal, adminSecondPage.body().at("/data/items/0"));
            assertEquals(alias, orders.selectById(id).getUserId());
            assertEquals(List.of(alias, user), orders.selectByUserId(user).stream().map(Order::getUserId).toList());
            assertTrue(before.equals(orderState(sql, user, product)), "Receipt reads must preserve stored order and ledger state");

            assertEquals(200, request(admin, "DELETE", "/api/admin/users/" + user, null).status());
            ObjectNode retained = receipt.deepCopy();
            retained.putNull("userId");
            retained.putNull("orderTable");
            var detachedDetail = request(admin, "GET", "/api/orders/" + id, null);
            assertEquals(200, detachedDetail.status());
            assertEquals(retained, detachedDetail.body().path("data"));
            var detachedPage = request(admin, "GET", "/api/admin/orders?size=1", null);
            assertEquals(200, detachedPage.status());
            assertEquals(retained, detachedPage.body().at("/data/items/0"));
            assertEquals(initialTotal + 2, detachedPage.body().at("/data/total").intValue());
        } finally {
            for (int id : createdIds) sql.update("DELETE FROM pubburi.t_order WHERE o_id=?", id);
            users.removeUser(user);
            sql.update("DELETE FROM pubburi.t_product WHERE id=? AND name LIKE 'ci_jpa_write_%'", product);
        }
    }

    @Test void createdReceiptIsBuiltBeforeTheOrderBecomesVisibleToOtherTransactions() throws Exception {
        var sql = control(); var admin = loggedIn("ADMIN"); String user = addUser();
        int product = create(admin, ownName()); var buyer = loginUser(user);
        var executor = Executors.newSingleThreadExecutor();
        var receiptPending = new CountDownLatch(1); var release = new CountDownLatch(1);
        var createdId = new AtomicInteger();
        try {
            var source = sourceIdentity(sql);
            doAnswer(call -> {
                createdId.set(call.getArgument(0)); receiptPending.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
                return call.callRealMethod();
            }).when(orders).selectOrderInfo(anyInt());
            var creating = executor.submit(() -> request(buyer, "POST", "/api/orders", order(product, 2)));
            assertTrue(receiptPending.await(5, TimeUnit.SECONDS)); int id = createdId.get(); assertTrue(id > 0);
            assertEquals(0, sql.queryForObject("SELECT count(*) FROM pubburi.t_order WHERE o_id=?", Integer.class, id));
            assertEquals(404, request(admin, "DELETE", "/api/admin/orders/" + id, null).status());
            release.countDown(); var created = creating.get(5, TimeUnit.SECONDS);
            assertEquals(201, created.status()); var receipt = created.body().path("data");
            assertEquals(id, receipt.path("oId").intValue()); assertEquals(user, receipt.path("userId").textValue());
            assertEquals("ORDER_SNAPSHOT", receipt.path("priceBasis").textValue());
            assertEquals(2400, receipt.path("totalPrice").intValue()); assertEquals(1, receipt.path("details").size());
            assertEquals(product, receipt.at("/details/0/productId").intValue());
            assertEquals(2, receipt.at("/details/0/quantity").intValue());
            assertEquals(1200, receipt.at("/details/0/unitPrice").intValue());
            assertEquals(2400, receipt.at("/details/0/sumPrice").intValue());
            assertEquals(1, sql.queryForObject("""
                SELECT count(*) FROM pubburi.t_order o
                JOIN pubburi.t_order_detail d ON d.order_id=o.o_id
                JOIN pubburi.t_stamp s ON s.order_id=o.o_id AND s.user_id=o.user_id
                WHERE o.o_id=? AND o.user_id=? AND o.total_price=2400
                  AND d.product_id=? AND d.quantity=2 AND d.unit_price=1200 AND d.sum_price=2400 AND s.quantity=2
                """, Integer.class, id, user, product));
            assertEquals(2, sql.queryForObject("SELECT stamps FROM pubburi.t_user WHERE id=?", Integer.class, user));
            assertEquals(2, sql.queryForObject("SELECT order_count FROM pubburi.t_product WHERE id=?", Integer.class, product));
            var emitted = events(sql, product); assertEquals(2, emitted.size());
            assertEquals("PENDING", emitted.get(1).get("status"));
            assertEquals(2, json.readTree((String) emitted.get(1).get("payload")).path("document").path("orderCount").intValue());
            assertEquals(source, sourceIdentity(sql)); reset(orders);
            assertEquals(receipt, request(buyer, "GET", "/api/orders/" + id, null).body().path("data"));
            assertEquals(200, request(admin, "DELETE", "/api/admin/orders/" + id, null).status());
            assertEquals(404, request(buyer, "GET", "/api/orders/" + id, null).status());
        } finally {
            release.countDown(); reset(orders); executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)); clean(sql, user, product);
        }
    }

    @Test void committedDeleteCannotMixOrderHeadersDetailsAndPageTotal() throws Exception {
        for (String route : List.of("user", "admin", "detail")) {
            var sql = control(); var admin = loggedIn("ADMIN"); String user = addUser();
            int product = create(admin, ownName()); var buyer = loginUser(user);
            var executor = Executors.newSingleThreadExecutor();
            var headersRead = new CountDownLatch(1); var deletionCommitted = new CountDownLatch(1);
            try {
                var created = request(buyer, "POST", "/api/orders", order(product, 2));
                assertEquals(201, created.status());
                int id = created.body().at("/data/oId").intValue();
                String path = switch (route) {
                    case "user" -> "/api/users/" + user + "/orders?size=100";
                    case "admin" -> "/api/admin/orders?size=100";
                    default -> "/api/orders/" + id;
                };
                var reader = route.equals("admin") ? admin : buyer;
                var before = request(reader, "GET", path, null);
                assertEquals(200, before.status());
                doAnswer(call -> {
                    headersRead.countDown();
                    assertTrue(deletionCommitted.await(5, TimeUnit.SECONDS));
                    return call.callRealMethod();
                }).when(orders).getOrderDetailInfoByOrderIds(anyList());
                var reading = executor.submit(() -> request(reader, "GET", path, null));
                assertTrue(headersRead.await(5, TimeUnit.SECONDS));
                assertEquals(200, request(admin, "DELETE", "/api/admin/orders/" + id, null).status());
                assertEquals(0, sql.queryForObject("SELECT count(*) FROM pubburi.t_order WHERE o_id=?", Integer.class, id));
                deletionCommitted.countDown();
                var during = reading.get(5, TimeUnit.SECONDS);
                assertEquals(200, during.status());
                assertEquals(before.body(), during.body(), route + " must retain its original complete receipt snapshot");
                reset(orders);
                var after = request(reader, "GET", path, null);
                if (route.equals("detail")) {
                    assertEquals(404, after.status());
                } else {
                    assertEquals(200, after.status());
                    assertEquals(before.body().at("/data/total").intValue() - 1, after.body().at("/data/total").intValue());
                    for (var row : after.body().at("/data/items")) assertNotEquals(id, row.path("oId").intValue());
                    if (route.equals("user")) assertTrue(after.body().at("/data/items").isEmpty());
                }
            } finally {
                deletionCommitted.countDown(); reset(orders); executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
                clean(sql, user, product);
            }
        }
    }

    @Test void commonPageOffsetsRejectWrappedPagesAcrossUserAndAdminLists() throws Exception {
        var sql = control(); var admin = loggedIn("ADMIN"); String user = addUser();
        int product = create(admin, ownName()); var buyer = loginUser(user);
        try {
            var created = request(buyer, "POST", "/api/orders", order(product, 2));
            assertEquals(201, created.status());
            var receipt = created.body().path("data");
            var before = orderState(sql, user, product);
            String owned = "/api/users/" + user + "/orders";
            for (String path : List.of(owned, "/api/admin/orders", "/api/admin/users", "/api/admin/comments")) {
                var reader = path.equals(owned) ? buyer : admin;
                var first = request(reader, "GET", path + "?page=1&size=4", null);
                assertEquals(200, first.status());
                for (String query : List.of("page=2147483647&size=100", "page=1073741825&size=4",
                        "page=42949674&size=100", "page=21474838&size=100")) {
                    var refused = request(reader, "GET", path + "?" + query, null);
                    assertEquals(400, refused.status(), path + "?" + query);
                    assertEquals("BAD_REQUEST", refused.body().at("/error/code").textValue());
                    assertTrue(refused.body().path("data").isNull());
                }
                var high = request(reader, "GET", path + "?page=2147483647&size=1", null);
                assertEquals(200, high.status());
                assertTrue(high.body().at("/data/items").isEmpty());
                assertEquals(first.body().at("/data/total"), high.body().at("/data/total"));
                assertEquals(2147483647, high.body().at("/data/page").intValue());
            }
            var refreshed = request(buyer, "GET", owned + "?size=4", null);
            assertEquals(1, refreshed.body().at("/data/total").intValue());
            assertEquals(receipt, refreshed.body().at("/data/items/0"));
            assertEquals(403, request(loggedIn("USER"), "GET", owned + "?page=1&size=4", null).status());
            assertEquals(before, orderState(sql, user, product));
        } finally { clean(sql, user, product); }
    }

    @Test void concurrentOrdersKeepAtomicCountersAndProducerVersionsAndInvalidOrderRollsBack() throws Exception {
        var sql = control(); var admin = loggedIn("ADMIN"); String user = addUser(); int product = create(admin, ownName());
        var one = loginUser(user); var two = loginUser(user); var executor = Executors.newFixedThreadPool(2);
        try {
            var before = orderState(sql, user, product);
            var invalid = Map.of("details", List.of(Map.of("productId", product, "quantity", 1), Map.of("productId", Integer.MAX_VALUE, "quantity", 1)));
            assertEquals(400, request(one, "POST", "/api/orders", invalid).status());
            assertEquals(before, orderState(sql, user, product));
            assertEquals(400, request(one, "POST", "/api/orders", order(product, Integer.MAX_VALUE)).status());
            assertEquals(before, orderState(sql, user, product));
            var overflow = Map.of("details", List.of(Map.of("productId", product, "quantity", Integer.MAX_VALUE), Map.of("productId", product, "quantity", 1)));
            assertEquals(400, request(one, "POST", "/api/orders", overflow).status());
            assertEquals(before, orderState(sql, user, product));
            var start = new CountDownLatch(1);
            var first = executor.submit(() -> { start.await(); return request(one, "POST", "/api/orders", order(product, 2)); });
            var second = executor.submit(() -> { start.await(); return request(two, "POST", "/api/orders", order(product, 3)); });
            start.countDown(); assertEquals(201, first.get(12, TimeUnit.SECONDS).status()); assertEquals(201, second.get(12, TimeUnit.SECONDS).status());
            assertEquals(5, sql.queryForObject("SELECT stamps FROM pubburi.t_user WHERE id=?", Integer.class, user));
            assertEquals(5, sql.queryForObject("SELECT order_count FROM pubburi.t_product WHERE id=?", Integer.class, product));
            assertEquals(5, sql.queryForObject("SELECT sum(quantity) FROM pubburi.t_stamp WHERE user_id=?", Integer.class, user));
            var events = events(sql, product); assertEquals(List.of(1L, 2L, 3L), events.stream().map(e -> e.get("source_version")).toList());
            assertEquals(5, json.readTree((String) events.get(2).get("payload")).path("document").path("orderCount").intValue());
            assertTrue(events.stream().allMatch(e -> "PENDING".equals(e.get("status"))));
            int id = first.get().body().path("data").path("oId").intValue();
            var otherAdmin = loggedIn("ADMIN"); var deleteStart = new CountDownLatch(1);
            var deleteOne = executor.submit(() -> { deleteStart.await(); return request(admin, "DELETE", "/api/admin/orders/" + id, null).status(); });
            var deleteTwo = executor.submit(() -> { deleteStart.await(); return request(otherAdmin, "DELETE", "/api/admin/orders/" + id, null).status(); });
            deleteStart.countDown();
            assertEquals(Set.of(200, 404), Set.of(deleteOne.get(12, TimeUnit.SECONDS), deleteTwo.get(12, TimeUnit.SECONDS)));
        } finally { executor.shutdownNow(); assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS)); clean(sql, user, product); }
    }

    @Test void concurrentOrdersInOppositeItemOrderBothCommitAndKeepReceiptOrder() throws Exception {
        var sql = control();
        var admin = loggedIn("ADMIN");
        String ascendingOwner = addUser(), descendingOwner = addUser();
        int lower = create(admin, ownName()), higher = create(admin, ownName());
        var buyer = loginUser(descendingOwner);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var descendingBody = Map.of("details", List.of(Map.of("productId", higher, "quantity", 2),
                Map.of("productId", lower, "quantity", 2)));
            var ascending = new Order();
            ascending.setUserId(ascendingOwner);
            ascending.setOrderType("TAKEOUT");
            var reverseRequest = new TransactionTemplate(transactions).execute(status -> {
                int transactionPid = runtime.queryForObject("SELECT pg_backend_pid()", Integer.class);
                runtime.queryForObject("SELECT id FROM pubburi.t_product WHERE id=? FOR UPDATE", Integer.class, lower);
                var queued = executor.submit(() -> request(buyer, "POST", "/api/orders", descendingBody));
                // Continue only after PostgreSQL confirms the other order is waiting on this transaction.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                boolean waiting = false;
                while (!waiting && !queued.isDone() && System.nanoTime() < deadline) {
                    waiting = Boolean.TRUE.equals(sql.queryForObject("""
                        SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                        WHERE datname=current_database() AND ?=ANY(pg_blocking_pids(pid)))
                        """, Boolean.class, transactionPid));
                    if (!waiting) LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
                }
                assertTrue(waiting, "The opposite order did not reach the reserved product");
                assertEquals(1, service.makeOrder(ascending, List.of(orderDetail(lower), orderDetail(higher))));
                return queued;
            });
            var descending = reverseRequest.get(8, TimeUnit.SECONDS);
            assertEquals(201, descending.status());
            var receipt = descending.body().path("data");
            assertEquals(higher, receipt.path("details").get(0).path("productId").intValue());
            assertEquals(lower, receipt.path("details").get(1).path("productId").intValue());
            assertEquals(4800, receipt.path("totalPrice").intValue());
            assertEquals(2400, service.getOrderInfo(ascending.getoId()).getTotalPrice());
            for (int id : List.of(lower, higher)) {
                assertEquals(3, sql.queryForObject("SELECT order_count FROM pubburi.t_product WHERE id=?", Integer.class, id));
                assertEquals(List.of(1L, 2L, 3L), events(sql, id).stream().map(event -> event.get("source_version")).toList());
            }
        } finally {
            executor.shutdown();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
            clean(sql, ascendingOwner, lower);
            clean(sql, descendingOwner, higher);
        }
    }

    private OrderDetail orderDetail(int productId) {
        var detail = new OrderDetail();
        detail.setProductId(productId);
        detail.setQuantity(1);
        return detail;
    }

    @Test void nullableImportedHistoryAndUtcMonthQueriesAndLeastPrivilegesArePreserved() throws Exception {
        var sql = control(); String user = addUser(); var ids = new ArrayList<Integer>();
        try {
            ids.add(sql.queryForObject("INSERT INTO pubburi.t_order(user_id,order_type,order_time,completed,total_price,price_basis) VALUES(?,'TAKEOUT',NULL,NULL,NULL,'LEGACY_ESTIMATE') RETURNING o_id", Integer.class, user));
            int recent = sql.queryForObject("INSERT INTO pubburi.t_order(user_id,order_type,order_time) VALUES(?,'TAKEOUT',CURRENT_TIMESTAMP-INTERVAL '15 days') RETURNING o_id", Integer.class, user); ids.add(recent);
            int older = sql.queryForObject("INSERT INTO pubburi.t_order(user_id,order_type,order_time) VALUES(?,'TAKEOUT',CURRENT_TIMESTAMP-INTERVAL '2 months') RETURNING o_id", Integer.class, user); ids.add(older);
            int old = sql.queryForObject("INSERT INTO pubburi.t_order(user_id,order_type,order_time) VALUES(?,'TAKEOUT',CURRENT_TIMESTAMP-INTERVAL '7 months') RETURNING o_id", Integer.class, user); ids.add(old);
            var absent = orders.selectById(ids.get(0)); assertNull(absent.getOrderTime()); assertNull(absent.getCompleted()); assertNull(absent.getTotalPrice());
            assertEquals(List.of(recent), orders.getLastMonthOrder(user).stream().map(o -> o.getoId()).toList());
            assertEquals(List.of(older, recent), orders.getLast6MonthOrder(user).stream().map(o -> o.getoId()).toList());
            Instant time = sql.queryForObject("SELECT order_time FROM pubburi.t_order WHERE o_id=?", java.sql.Timestamp.class, recent).toInstant();
            assertEquals(time, orders.selectById(recent).getOrderTime().toInstant());
            for (String denied : List.of("UPDATE pubburi.t_order SET price_basis=price_basis WHERE false", "UPDATE pubburi.t_order SET user_id=user_id WHERE false", "UPDATE pubburi.t_order_detail SET quantity=quantity WHERE false", "DELETE FROM pubburi.t_stamp WHERE false", "SELECT setval('pubburi.t_order_o_id_seq',1)", "TRUNCATE pubburi.t_order_detail")) {
                var error = assertThrows(DataAccessException.class, () -> runtime.execute(denied));
                assertEquals("42501", ((SQLException) error.getMostSpecificCause()).getSQLState());
            }
        } finally { for (int id : ids) sql.update("DELETE FROM pubburi.t_order WHERE o_id=? AND user_id=?", id, user); assertEquals(1, users.removeUser(user)); }
    }
    @Test void recentWindowUsesStatementTimeWhenCalledInsideAnOlderTransaction() {
        var sql = control(); String user = addUser(); var ids = new ArrayList<Integer>();
        try {
            new TransactionTemplate(transactions).execute(status -> {
                runtime.queryForObject("SELECT CURRENT_TIMESTAMP", java.sql.Timestamp.class); // start this transaction's clock
                sql.execute("SELECT pg_sleep(0.25)");
                int id = sql.queryForObject("INSERT INTO pubburi.t_order(user_id,order_type,order_time) VALUES(?,'TAKEOUT',statement_timestamp()-INTERVAL '1 month'-INTERVAL '0.1 seconds') RETURNING o_id", Integer.class, user);
                ids.add(id);
                assertFalse(orders.getLastMonthOrder(user).stream().anyMatch(o -> o.getoId() == id));
                assertTrue(orders.getLast6MonthOrder(user).stream().anyMatch(o -> o.getoId() == id));
                return null;
            });
        } finally { for (int id : ids) sql.update("DELETE FROM pubburi.t_order WHERE o_id=? AND user_id=?", id, user); assertEquals(1, users.removeUser(user)); }
    }
    @Test void insertedTimeUsesTheDatabaseStatementClockInsideAnOlderTransaction() {
        var sql = control(); String user = addUser(); var ids = new ArrayList<Integer>();
        try {
            new TransactionTemplate(transactions).execute(status -> {
                runtime.queryForObject("SELECT CURRENT_TIMESTAMP", java.sql.Timestamp.class);
                sql.execute("SELECT pg_sleep(0.25)");
                Instant lower = sql.queryForObject("SELECT statement_timestamp()", java.sql.Timestamp.class).toInstant();
                var value = new com.pubburi.pub.model.dto.Order(); value.setUserId(user); value.setOrderType("TAKEOUT");
                value.setCompleted("N"); value.setTotalPrice(0); value.setPriceBasis("ORDER_SNAPSHOT");
                assertEquals(1, orders.insert(value)); ids.add(value.getoId());
                Instant stored = orders.selectById(value.getoId()).getOrderTime().toInstant();
                Instant upper = sql.queryForObject("SELECT statement_timestamp()", java.sql.Timestamp.class).toInstant();
                assertFalse(stored.isBefore(lower), () -> "statement clock lower="+lower+", stored="+stored+", upper="+upper);
                assertFalse(stored.isAfter(upper), () -> "statement clock lower="+lower+", stored="+stored+", upper="+upper);
                return null;
            });
        } finally { for (int id : ids) sql.update("DELETE FROM pubburi.t_order WHERE o_id=? AND user_id=?", id, user); assertEquals(1, users.removeUser(user)); }
    }
    private Set<String> keys(com.fasterxml.jackson.databind.JsonNode value) { var names = new HashSet<String>(); value.fieldNames().forEachRemaining(names::add); return names; }
}
