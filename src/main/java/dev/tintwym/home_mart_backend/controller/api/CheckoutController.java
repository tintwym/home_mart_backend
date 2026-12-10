package dev.tintwym.home_mart_backend.controller.api;

import dev.tintwym.home_mart_backend.config.ShopProperties;
import dev.tintwym.home_mart_backend.dto.ApiRequests.LocalPayRequest;
import dev.tintwym.home_mart_backend.entity.CartItem;
import dev.tintwym.home_mart_backend.entity.Listing;
import dev.tintwym.home_mart_backend.entity.OrderEntity;
import dev.tintwym.home_mart_backend.entity.OrderItem;
import dev.tintwym.home_mart_backend.mapper.ApiJson;
import dev.tintwym.home_mart_backend.repository.CartItemRepository;
import dev.tintwym.home_mart_backend.repository.ListingRepository;
import dev.tintwym.home_mart_backend.repository.OrderItemRepository;
import dev.tintwym.home_mart_backend.repository.OrderRepository;
import dev.tintwym.home_mart_backend.service.GeoRegionService;
import dev.tintwym.home_mart_backend.service.ListingSoldService;
import dev.tintwym.home_mart_backend.service.MmqrCheckoutService;
import dev.tintwym.home_mart_backend.service.OrderFulfillmentService;
import dev.tintwym.home_mart_backend.service.OrderStatuses;
import dev.tintwym.home_mart_backend.service.ShopConfig;
import dev.tintwym.home_mart_backend.utility.ApiResponses;
import dev.tintwym.home_mart_backend.utility.AuthSupport;
import dev.tintwym.home_mart_backend.utility.UlidService;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class CheckoutController {

    private final CartItemRepository cartItemRepository;
    private final ListingRepository listingRepository;
    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final GeoRegionService geoRegionService;
    private final ListingSoldService listingSoldService;
    private final OrderFulfillmentService orderFulfillmentService;
    private final MmqrCheckoutService mmqrCheckoutService;
    private final ShopProperties shopProperties;

    public CheckoutController(
            CartItemRepository cartItemRepository,
            ListingRepository listingRepository,
            OrderRepository orderRepository,
            OrderItemRepository orderItemRepository,
            GeoRegionService geoRegionService,
            ListingSoldService listingSoldService,
            OrderFulfillmentService orderFulfillmentService,
            MmqrCheckoutService mmqrCheckoutService,
            ShopProperties shopProperties) {
        this.cartItemRepository = cartItemRepository;
        this.listingRepository = listingRepository;
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.geoRegionService = geoRegionService;
        this.listingSoldService = listingSoldService;
        this.orderFulfillmentService = orderFulfillmentService;
        this.mmqrCheckoutService = mmqrCheckoutService;
        this.shopProperties = shopProperties;
    }

    @PostMapping("/checkout")
    @Transactional
    public ResponseEntity<?> checkout(
            HttpServletRequest request,
            @RequestParam(required = false) String region,
            @RequestParam(required = false) String dealMethod,
            @RequestBody(required = false) Map<String, Object> bodyIn) {
        String userId = AuthSupport.currentUserId();
        List<CartItem> cartItems = cartItemRepository.findByUserId(userId);
        if (cartItems.isEmpty()) {
            return ApiResponses.unprocessable("Your cart is empty.");
        }

        String requestedDeal = dealMethod;
        String shippingAddress = null;
        if (bodyIn != null) {
            if (requestedDeal == null && bodyIn.get("deal_method") != null) {
                requestedDeal = String.valueOf(bodyIn.get("deal_method"));
            }
            if (bodyIn.get("shipping_address") != null) {
                shippingAddress = String.valueOf(bodyIn.get("shipping_address")).trim();
            }
        }
        if (requestedDeal == null || requestedDeal.isBlank()) {
            requestedDeal = "meetup";
        }
        requestedDeal = requestedDeal.trim().toLowerCase();
        if (!Set.of("meetup", "shipping", "cod").contains(requestedDeal)) {
            return ApiResponses.unprocessable("deal_method must be meetup, shipping, or cod.");
        }
        if (("shipping".equals(requestedDeal) || "cod".equals(requestedDeal))
                && (shippingAddress == null || shippingAddress.isBlank())) {
            return ApiResponses.unprocessable("shipping_address is required for shipping/COD.");
        }

        List<String> listingIds = cartItems.stream().map(CartItem::getListingId).toList();
        Map<String, Listing> listingsById = new LinkedHashMap<>();
        for (Listing l : listingRepository.findDetailedByIdIn(listingIds)) {
            listingsById.put(l.getId(), l);
        }

        BigDecimal total = BigDecimal.ZERO;
        List<OrderItem> pendingItems = new ArrayList<>();
        List<Listing> purchasableListings = new ArrayList<>();
        for (CartItem cartItem : cartItems) {
            Listing listing = listingsById.get(cartItem.getListingId());
            if (listing == null || userId.equals(listing.getUserId()) || listing.isHidden()) {
                continue;
            }
            if (listingSoldService.isSold(listing.getId())) {
                continue;
            }
            if (("shipping".equals(requestedDeal) || "cod".equals(requestedDeal))
                    && !listing.isShippingEnabled()
                    && !"shipping".equalsIgnoreCase(listing.getDealMethod())
                    && !"both".equalsIgnoreCase(listing.getDealMethod())) {
                return ApiResponses.unprocessable(
                        "Listing \"" + listing.getTitle() + "\" does not support shipping.");
            }
            OrderItem item = new OrderItem();
            item.setId(UlidService.newUlid());
            item.setListingId(listing.getId());
            item.setQuantity(1);
            item.setPrice(listing.getPrice());
            pendingItems.add(item);
            purchasableListings.add(listing);
            String sellerRegion = listing.getUser() != null ? listing.getUser().getRegion() : null;
            total = total.add(ShopConfig.listingPriceUsd(listing.getPrice(), sellerRegion));
        }
        if (pendingItems.isEmpty()) {
            return ApiResponses.unprocessable("No purchasable items in cart.");
        }

        String detected = geoRegionService.detect(request);
        String flowRegion = resolveCheckoutRegion(purchasableListings, detected, region);
        String paymentFlow;
        List<String> availableMethods;
        if ("MM".equals(flowRegion)) {
            paymentFlow = "c2c_mm";
            availableMethods = new ArrayList<>(ShopConfig.MYANMAR_PAYMENT_METHODS);
            availableMethods.add("meetup");
        } else if ("VN".equals(flowRegion)) {
            paymentFlow = "c2c_vn";
            availableMethods = new ArrayList<>(List.of("meetup", "vnqr"));
            availableMethods.addAll(ShopConfig.VIETNAM_PAYMENT_METHODS.stream()
                    .filter(m -> !availableMethods.contains(m))
                    .toList());
        } else {
            paymentFlow = "stripe";
            availableMethods = List.of("card");
        }

        orderFulfillmentService.releaseBuyerReservations(userId, null);

        OrderEntity order = new OrderEntity();
        order.setId(UlidService.newUlid());
        order.setUserId(userId);
        order.setStatus(OrderStatuses.PENDING);
        order.setTotal(total);
        order.setDealMethod(requestedDeal);
        order.setShippingAddress(shippingAddress);
        orderRepository.save(order);

        for (OrderItem item : pendingItems) {
            item.setOrderId(order.getId());
            orderItemRepository.save(item);
        }

        orderFulfillmentService.markReserved(order);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("order", orderJson(order));
        body.put("payment_flow", paymentFlow);
        body.put("available_methods", availableMethods);
        body.put("flow_region", flowRegion);
        if ("c2c_mm".equals(paymentFlow) || "c2c_vn".equals(paymentFlow)) {
            body.put("flow", "c2c");
            body.put("default_method", "c2c_mm".equals(paymentFlow) ? "mmqr" : "meetup");
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(body);
    }

    @PostMapping("/checkout/mm/pay")
    @Transactional
    public ResponseEntity<?> payMyanmar(@RequestBody LocalPayRequest request) {
        return arrangeC2c(request, "MM");
    }

    @PostMapping("/checkout/vn/pay")
    @Transactional
    public ResponseEntity<?> payVietnam(@RequestBody LocalPayRequest request) {
        return arrangeC2c(request, "VN");
    }

    @PostMapping("/checkout/mm/arrange")
    @Transactional
    public ResponseEntity<?> arrangeMyanmar(@RequestBody LocalPayRequest request) {
        return arrangeC2c(request, "MM");
    }

    @PostMapping("/checkout/vn/arrange")
    @Transactional
    public ResponseEntity<?> arrangeVietnam(@RequestBody LocalPayRequest request) {
        return arrangeC2c(request, "VN");
    }

    @GetMapping("/checkout/mm")
    @Transactional(readOnly = true)
    public ResponseEntity<?> myanmarCheckout(@RequestParam String orderId) {
        String userId = AuthSupport.currentUserId();
        OrderEntity order = orderRepository.findById(orderId).orElse(null);
        if (order == null
                || !userId.equals(order.getUserId())
                || !(OrderStatuses.PENDING.equals(order.getStatus())
                        || OrderStatuses.RESERVED.equals(order.getStatus()))) {
            return ApiResponses.notFound("Order not found.");
        }
        if (!"MM".equals(resolveOrderRegion(order))) {
            return ApiResponses.unprocessable("This order is not eligible for Myanmar checkout.");
        }

        Map<String, Object> orderMap = orderJson(order);
        orderMap.put(
                "total_mmk",
                ShopConfig.convertFromUsd(
                                order.getTotal() == null ? BigDecimal.ZERO : order.getTotal(),
                                "MMK")
                        .setScale(0, java.math.RoundingMode.HALF_UP));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("order", orderMap);
        body.put("mmqr", mmqrCheckoutService.buildMmqrForOrder(order));
        List<String> methods = new ArrayList<>(ShopConfig.MYANMAR_PAYMENT_METHODS);
        methods.add("meetup");
        body.put("payment_methods", methods);
        body.put("default_method", "mmqr");
        body.put("merchant", merchantJson());
        body.put("region", "MM");
        return ResponseEntity.ok(body);
    }

    @GetMapping("/orders/sold")
    @Transactional(readOnly = true)
    public ResponseEntity<?> soldOrders() {
        String sellerId = AuthSupport.currentUserId();
        List<Map<String, Object>> data = orderRepository
                .findSoldForSeller(sellerId, OrderStatuses.SELLER_VISIBLE)
                .stream()
                .map(this::orderJson)
                .toList();
        return ResponseEntity.ok(Map.of("data", data));
    }

    @PostMapping("/orders/{id}/buyer-paid")
    @Transactional
    public ResponseEntity<?> buyerPaid(@PathVariable String id) {
        String userId = AuthSupport.currentUserId();
        OrderEntity order = orderRepository.findById(id).orElse(null);
        if (order == null || !userId.equals(order.getUserId())) {
            return ApiResponses.notFound("Order not found.");
        }
        if (!OrderStatuses.ARRANGED.equals(order.getStatus())
                && !OrderStatuses.RESERVED.equals(order.getStatus())) {
            return ApiResponses.unprocessable("Order is not awaiting payment confirmation.");
        }
        if (!OrderStatuses.ARRANGED.equals(order.getStatus())) {
            order.setStatus(OrderStatuses.ARRANGED);
        }
        order.setBuyerPaidAt(java.time.Instant.now());
        if (order.getPaymentReference() == null || order.getPaymentReference().isBlank()) {
            order.setPaymentReference("buyer_claimed_paid");
        }
        orderRepository.save(order);
        return ResponseEntity.ok(Map.of(
                "order", orderJson(order),
                "message", "Marked as paid. Waiting for the seller to confirm."));
    }

    @PostMapping("/orders/{id}/mark-paid")
    @Transactional
    public ResponseEntity<?> markPaid(@PathVariable String id) {
        String sellerId = AuthSupport.currentUserId();
        OrderEntity order = orderRepository.findById(id).orElse(null);
        if (order == null || !isSellerOf(order, sellerId)) {
            return ApiResponses.notFound("Order not found.");
        }
        if (!OrderStatuses.ARRANGED.equals(order.getStatus())
                && !OrderStatuses.RESERVED.equals(order.getStatus())) {
            return ApiResponses.unprocessable("Only arranged orders can be marked paid.");
        }
        orderFulfillmentService.markPaid(order, "c2c", "seller_confirmed");
        return ResponseEntity.ok(Map.of(
                "order", orderJson(order),
                "message", "Payment confirmed."));
    }

    @PostMapping("/orders/{id}/cancel")
    @Transactional
    public ResponseEntity<?> cancelOrder(@PathVariable String id) {
        String userId = AuthSupport.currentUserId();
        OrderEntity order = orderRepository.findById(id).orElse(null);
        if (order == null) {
            return ApiResponses.notFound("Order not found.");
        }
        boolean buyer = userId.equals(order.getUserId());
        boolean seller = isSellerOf(order, userId);
        if (!buyer && !seller) {
            return ApiResponses.notFound("Order not found.");
        }
        if (OrderStatuses.PAID.equals(order.getStatus())
                || OrderStatuses.COMPLETED.equals(order.getStatus())
                || OrderStatuses.CANCELLED.equals(order.getStatus())) {
            return ApiResponses.unprocessable("Order cannot be cancelled in its current state.");
        }
        order.setStatus(OrderStatuses.CANCELLED);
        orderRepository.save(order);
        return ResponseEntity.ok(Map.of(
                "order", orderJson(order),
                "message", "Order cancelled."));
    }

    @PostMapping("/orders/{id}/complete")
    @Transactional
    public ResponseEntity<?> completeOrder(@PathVariable String id) {
        String userId = AuthSupport.currentUserId();
        OrderEntity order = orderRepository.findById(id).orElse(null);
        if (order == null) {
            return ApiResponses.notFound("Order not found.");
        }
        boolean buyer = userId.equals(order.getUserId());
        boolean seller = isSellerOf(order, userId);
        if (!buyer && !seller) {
            return ApiResponses.notFound("Order not found.");
        }
        if (!OrderStatuses.PAID.equals(order.getStatus())
                && !OrderStatuses.ARRANGED.equals(order.getStatus())) {
            return ApiResponses.unprocessable("Order cannot be completed in its current state.");
        }
        orderFulfillmentService.markCompleted(order);
        return ResponseEntity.ok(Map.of(
                "order", orderJson(order),
                "message", "Order marked completed."));
    }

    @GetMapping("/orders")
    @Transactional(readOnly = true)
    public ResponseEntity<?> orders() {
        String userId = AuthSupport.currentUserId();
        List<Map<String, Object>> data = orderRepository.findByUserIdOrderByCreatedAtDesc(userId).stream()
                .filter(o -> OrderStatuses.BUYER_VISIBLE.contains(o.getStatus())
                        || OrderStatuses.PENDING.equals(o.getStatus()))
                .map(this::orderJson)
                .toList();
        return ResponseEntity.ok(Map.of("data", data));
    }

    private ResponseEntity<?> arrangeC2c(LocalPayRequest request, String requiredRegion) {
        String userId = AuthSupport.currentUserId();
        if (request.orderId() == null) {
            return ApiResponses.unprocessable("order_id is required.");
        }
        OrderEntity order = orderRepository.findById(request.orderId()).orElse(null);
        if (order == null
                || !userId.equals(order.getUserId())
                || !(OrderStatuses.PENDING.equals(order.getStatus())
                        || OrderStatuses.RESERVED.equals(order.getStatus()))) {
            return ApiResponses.notFound("Order not found.");
        }
        String orderRegion = resolveOrderRegion(order);
        if (!requiredRegion.equals(orderRegion)) {
            return ApiResponses.unprocessable("This order is not eligible for " + requiredRegion + " meetup checkout.");
        }
        if (orderFulfillmentService.hasSoldConflictExcluding(order.getId())) {
            return ApiResponses.unprocessable("One or more items were already reserved or sold.");
        }
        String method = request.method() == null || request.method().isBlank()
                ? "meetup"
                : request.method().trim();
        String reference = request.identifier() == null || request.identifier().isBlank()
                ? method
                : request.identifier().trim();
        order.setPaymentGateway("c2c");
        order.setPaymentReference(reference);
        order.setStatus(OrderStatuses.ARRANGED);
        if (!"meetup".equalsIgnoreCase(method)) {
            order.setBuyerPaidAt(java.time.Instant.now());
        }
        orderRepository.save(order);
        cartItemRepository.deleteByUserId(userId);
        String message = "meetup".equalsIgnoreCase(method)
                ? "Meetup arranged. Chat with the seller to pay and meet."
                : "Payment details submitted. The seller will confirm when funds arrive.";
        return ResponseEntity.ok(Map.of(
                "order", orderJson(order),
                "message", message));
    }

    private boolean isSellerOf(OrderEntity order, String sellerId) {
        return orderItemRepository.findByOrderId(order.getId()).stream()
                .map(OrderItem::getListingId)
                .map(listingRepository::findById)
                .flatMap(java.util.Optional::stream)
                .anyMatch(l -> sellerId.equals(l.getUserId()));
    }

    private String resolveOrderRegion(OrderEntity order) {
        List<OrderItem> items = orderItemRepository.findByOrderId(order.getId());
        List<String> ids = items.stream().map(OrderItem::getListingId).toList();
        List<Listing> listings = ids.isEmpty() ? List.of() : listingRepository.findDetailedByIdIn(ids);
        return resolveCheckoutRegion(listings, null, null);
    }

    static String resolveCheckoutRegion(
            List<Listing> listings, String buyerGeo, String requested) {
        Set<String> regions = new HashSet<>();
        for (Listing listing : listings) {
            String r = listing.getUser() != null ? listing.getUser().getRegion() : null;
            if (r != null && !r.isBlank()) {
                regions.add(r.trim().toUpperCase());
            }
        }
        if (regions.size() == 1) {
            String only = regions.iterator().next();
            if ("MM".equals(only) || "VN".equals(only)) {
                return only;
            }
            return "STRIPE";
        }
        if (regions.isEmpty()) {
            String fallback = requested != null && !requested.isBlank()
                    ? requested.trim().toUpperCase()
                    : buyerGeo;
            if ("MM".equals(fallback) || "VN".equals(fallback)) {
                return fallback;
            }
        }
        return "STRIPE";
    }

    private Map<String, Object> orderJson(OrderEntity order) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", order.getId());
        map.put(
                "status",
                OrderStatuses.apiStatus(order.getStatus(), order.getBuyerPaidAt()));
        map.put("total", order.getTotal());
        map.put("payment_gateway", order.getPaymentGateway());
        map.put("payment_reference", order.getPaymentReference());
        map.put("stripe_session_id", order.getStripeSessionId());
        map.put("deal_method", order.getDealMethod());
        map.put("shipping_address", order.getShippingAddress());
        map.put("buyer_paid_at", ApiJson.formatInstant(order.getBuyerPaidAt()));
        map.put("created_at", ApiJson.formatInstant(order.getCreatedAt()));
        List<OrderItem> items = orderItemRepository.findByOrderId(order.getId());
        List<String> listingIds = items.stream().map(OrderItem::getListingId).toList();
        Set<String> sold = listingSoldService.soldAmong(listingIds);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (OrderItem item : items) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", item.getId());
            row.put("listing_id", item.getListingId());
            row.put("quantity", item.getQuantity());
            row.put("price", item.getPrice());
            listingRepository.findByIdWithRelations(item.getListingId())
                    .ifPresent(l -> row.put(
                            "listing",
                            ApiJson.listingSummaryJson(l, sold.contains(l.getId()))));
            rows.add(row);
        }
        map.put("items", rows);
        return map;
    }

    private Map<String, Object> merchantJson() {
        ShopProperties.Mmqr mmqr = shopProperties.getMmqr();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("name", mmqr.getMerchantName());
        map.put("id", mmqr.getMerchantId());
        map.put("city", mmqr.getMerchantCity());
        return map;
    }
}
