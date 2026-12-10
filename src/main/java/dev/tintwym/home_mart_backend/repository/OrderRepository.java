package dev.tintwym.home_mart_backend.repository;

import dev.tintwym.home_mart_backend.entity.OrderEntity;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderRepository extends JpaRepository<OrderEntity, String> {

    List<OrderEntity> findByUserId(String userId);

    List<OrderEntity> findByUserIdOrderByCreatedAtDesc(String userId);

    Optional<OrderEntity> findByStripeSessionId(String stripeSessionId);

    List<OrderEntity> findByUserIdAndStatusIn(String userId, Collection<String> statuses);

    @Query("""
            SELECT DISTINCT o FROM OrderEntity o
            JOIN OrderItem oi ON oi.orderId = o.id
            JOIN Listing l ON l.id = oi.listingId
            WHERE l.userId = :sellerId
              AND o.status IN :statuses
            ORDER BY o.createdAt DESC
            """)
    List<OrderEntity> findSoldForSeller(
            @Param("sellerId") String sellerId,
            @Param("statuses") Collection<String> statuses);
}
