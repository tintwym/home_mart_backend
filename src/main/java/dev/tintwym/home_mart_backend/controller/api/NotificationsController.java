package dev.tintwym.home_mart_backend.controller.api;

import dev.tintwym.home_mart_backend.entity.Message;
import dev.tintwym.home_mart_backend.entity.OrderEntity;
import dev.tintwym.home_mart_backend.entity.User;
import dev.tintwym.home_mart_backend.mapper.ApiJson;
import dev.tintwym.home_mart_backend.repository.MessageRepository;
import dev.tintwym.home_mart_backend.repository.OrderRepository;
import dev.tintwym.home_mart_backend.repository.UserRepository;
import dev.tintwym.home_mart_backend.service.OrderStatuses;
import dev.tintwym.home_mart_backend.utility.ApiResponses;
import dev.tintwym.home_mart_backend.utility.AuthSupport;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/notifications")
public class NotificationsController {

    private final MessageRepository messageRepository;
    private final UserRepository userRepository;
    private final OrderRepository orderRepository;

    public NotificationsController(
            MessageRepository messageRepository,
            UserRepository userRepository,
            OrderRepository orderRepository) {
        this.messageRepository = messageRepository;
        this.userRepository = userRepository;
        this.orderRepository = orderRepository;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public ResponseEntity<?> index() {
        String userId = AuthSupport.currentUserIdOrNull();
        if (userId == null || userId.isBlank()) {
            return ApiResponses.unauthorized("Unauthenticated.");
        }
        List<Map<String, Object>> out = new ArrayList<>();

        List<Message> unread = messageRepository.findUnreadForUser(userId);
        int limit = Math.min(20, unread.size());
        for (int i = 0; i < limit; i++) {
            Message m = unread.get(i);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("conversation_id", m.getConversationId());
            data.put("from_user_name", m.getUser() == null ? "Someone" : m.getUser().getName());
            data.put("body", m.getBody());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", m.getId());
            row.put("type", "new_message");
            row.put("data", data);
            row.put("created_at", ApiJson.formatInstant(m.getCreatedAt()));
            out.add(row);
        }

        Instant cutoff = Instant.now().minusSeconds(14L * 24 * 60 * 60);

        // Buyer purchase updates (recent only — avoid inbox spam).
        orderRepository
                .findByUserIdAndStatusIn(
                        userId,
                        List.of(OrderStatuses.ARRANGED, OrderStatuses.PAID, OrderStatuses.COMPLETED))
                .stream()
                .filter(o -> isRecent(o, cutoff))
                .limit(10)
                .forEach(order -> out.add(orderNotification(
                        order, "purchase", "Your order is " + order.getStatus())));

        // Seller sales updates (prioritize buyer-paid claims).
        orderRepository.findSoldForSeller(userId, OrderStatuses.SELLER_VISIBLE).stream()
                .filter(o -> isRecent(o, cutoff))
                .filter(o -> !OrderStatuses.CANCELLED.equals(o.getStatus())
                        || o.getBuyerPaidAt() != null)
                .sorted(Comparator.comparing(
                        (OrderEntity o) -> o.getBuyerPaidAt() != null
                                && OrderStatuses.ARRANGED.equals(o.getStatus()),
                        Comparator.reverseOrder()))
                .limit(10)
                .forEach(order -> {
                    String body =
                            order.getBuyerPaidAt() != null
                                            && OrderStatuses.ARRANGED.equals(order.getStatus())
                                    ? "Buyer marked an order as paid — confirm when funds arrive"
                                    : "Sale update: " + order.getStatus();
                    out.add(orderNotification(order, "sale", body));
                });

        out.sort(Comparator.comparing(
                (Map<String, Object> row) -> String.valueOf(row.get("created_at")),
                Comparator.nullsLast(Comparator.reverseOrder())));
        List<Map<String, Object>> trimmed =
                out.size() > 40 ? new ArrayList<>(out.subList(0, 40)) : out;
        return ResponseEntity.ok(trimmed);
    }

    private static boolean isRecent(OrderEntity order, Instant cutoff) {
        Instant at = order.getUpdatedAt() != null ? order.getUpdatedAt() : order.getCreatedAt();
        return at == null || !at.isBefore(cutoff);
    }

    private Map<String, Object> orderNotification(OrderEntity order, String kind, String body) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("order_id", order.getId());
        data.put(
                "status",
                OrderStatuses.apiStatus(order.getStatus(), order.getBuyerPaidAt()));
        data.put("body", body);
        data.put("kind", kind);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", "order-" + order.getId() + "-" + kind);
        row.put("type", "order_" + kind);
        row.put("data", data);
        row.put("created_at", ApiJson.formatInstant(
                order.getUpdatedAt() != null ? order.getUpdatedAt() : order.getCreatedAt()));
        return row;
    }

    @PostMapping("/{id}/read")
    @Transactional
    public ResponseEntity<Void> markRead(@PathVariable String id) {
        User user = userRepository.findById(AuthSupport.currentUserId()).orElse(null);
        if (user == null) {
            return ResponseEntity.status(401).build();
        }
        if (id != null && id.startsWith("order-")) {
            return ResponseEntity.noContent().build();
        }
        Message message = messageRepository.findById(id).orElse(null);
        if (message != null
                && !user.getId().equals(message.getUserId())
                && message.getReadAt() == null) {
            message.setReadAt(Instant.now());
            messageRepository.save(message);
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/read-all")
    @Transactional
    public ResponseEntity<Void> markAllRead() {
        User user = userRepository.findById(AuthSupport.currentUserId()).orElse(null);
        if (user == null) {
            return ResponseEntity.status(401).build();
        }
        for (Message message : messageRepository.findUnreadForUser(user.getId())) {
            message.setReadAt(Instant.now());
            messageRepository.save(message);
        }
        return ResponseEntity.noContent().build();
    }
}
