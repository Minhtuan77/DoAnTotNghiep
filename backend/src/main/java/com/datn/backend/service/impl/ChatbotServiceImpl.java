package com.datn.backend.service.impl;

import com.datn.backend.dto.request.ChatRequest;
import com.datn.backend.dto.response.*;
import com.datn.backend.entity.*;
import com.datn.backend.entity.enums.*;
import com.datn.backend.exception.ResourceNotFoundException;
import com.datn.backend.repository.*;
import com.datn.backend.service.ChatbotService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.text.NumberFormat;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ChatbotServiceImpl implements ChatbotService {
    private final ChatConversationRepository conversationRepository;
    private final ChatMessageRepository messageRepository;
    private final UserRepository userRepository;
    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;
    private final InventoryRepository inventoryRepository;
    private final OrderRepository orderRepository;
    private final ObjectMapper objectMapper;

    @Value("${ai.llm.base-url:https://generativelanguage.googleapis.com/v1beta/openai/}")
    private String llmBaseUrl;

    // Không đặt API key mặc định trong source code. Cấu hình bằng AI_LLM_API_KEY.
    @Value("${ai.llm.api-key:}")
    private String llmApiKey;

    @Value("${ai.llm.model:gemini-2.5-flash}")
    private String llmModel;

    private static final int MAX_PRODUCTS_IN_CONTEXT = 20;
    

    @Override
    @Transactional
    public ChatResponse send(Long userId, ChatRequest request) {
        String question = request.getMessage().trim();
        String sessionId = normalizeSession(request.getSessionId());
        ChatConversation conversation = resolveConversation(userId, sessionId, request.getConversationId());

        messageRepository.save(ChatMessage.builder()
                .conversation(conversation)
                .senderType(ChatSenderType.CUSTOMER)
                .messageText(question)
                .build());

        ProductSearchResult productSearch = searchProducts(question);
        String context = buildContext(userId, question, productSearch);

        List<ChatMessage> history = messageRepository
                .findTop30ByConversation_ConversationIdOrderByCreatedAtDesc(conversation.getConversationId());
        Collections.reverse(history);

        // Câu hỏi giá/tồn kho là dữ liệu định lượng: trả lời trực tiếp từ DB,
        // không để LLM tự diễn giải sai hoặc tự thêm sản phẩm không liên quan.
        String answer;
        if (isDirectCatalogFactQuestion(question)) {
            answer = directCatalogAnswer(productSearch, question);
        } else {
            answer = callLlm(question, context, history);
            if (answer == null || answer.isBlank()) {
                answer = localFallback(question, context, userId != null, productSearch);
            }
        }

        boolean escalate = answer.startsWith("NEED_HUMAN:");
        if (escalate) {
            answer = answer.substring("NEED_HUMAN:".length()).trim();
            conversation.setStatus(ChatConversationStatus.ESCALATED);
            conversationRepository.save(conversation);
        }

        ChatMessage reply = messageRepository.save(ChatMessage.builder()
                .conversation(conversation)
                .senderType(ChatSenderType.BOT)
                .messageText(answer)
                .build());

        return ChatResponse.builder()
                .conversationId(conversation.getConversationId())
                .status(conversation.getStatus())
                .reply(toMessage(reply))
                .build();
    }

    private ChatConversation resolveConversation(Long userId, String sessionId, Long id) {
        if (id != null) {
            Optional<ChatConversation> found = userId != null
                    ? conversationRepository.findByConversationIdAndUser_UserId(id, userId)
                    : conversationRepository.findByConversationIdAndSessionId(id, sessionId);
            ChatConversation conversation = found.orElseThrow(
                    () -> new ResourceNotFoundException("Không tìm thấy cuộc trò chuyện"));
            if (conversation.getStatus() == ChatConversationStatus.CLOSED) {
                throw new IllegalArgumentException("Cuộc trò chuyện đã đóng");
            }
            return conversation;
        }

        User user = userId == null ? null : userRepository.findById(userId).orElse(null);
        return conversationRepository.save(ChatConversation.builder()
                .user(user)
                .sessionId(sessionId)
                .status(ChatConversationStatus.OPEN)
                .build());
    }

    /**
     * Tìm kiếm theo điều kiện cứng trước, sau đó mới xếp hạng.
     * Khi câu hỏi có loại sản phẩm hoặc thương hiệu, sản phẩm không khớp
     * điều kiện đó tuyệt đối không được đưa vào context.
     */
    private ProductSearchResult searchProducts(String question) {
        String q = normalizeText(question);
        List<Product> active = productRepository.findByStatus(ProductStatus.ACTIVE);

        String requestedType = detectProductType(q);
        String requestedBrand = detectBrand(q, active);
        Set<Integer> matchedCategoryIds = findMatchingCategoryIds(q);
        boolean categoryIntent = !matchedCategoryIds.isEmpty();

        List<Product> candidates = active.stream()
                .filter(product -> requestedType == null || matchesProductType(product, requestedType))
                .filter(product -> requestedBrand == null || matchesBrand(product, requestedBrand))
                .filter(product -> !categoryIntent || isInMatchedCategoryTree(product, matchedCategoryIds))
                .toList();

        boolean broadCatalogQuestion = containsAny(q,
                "shop co nhung san pham nao", "cac san pham cua shop",
                "shop ban gi", "danh muc san pham", "san pham noi bat");

        if (requestedType == null && requestedBrand == null && !categoryIntent) {
            if (broadCatalogQuestion) {
                candidates = candidates.stream()
                        .sorted(Comparator.comparingInt(
                                (Product product) -> Optional.ofNullable(product.getSoldCount()).orElse(0))
                                .reversed())
                        .toList();
            } else {
                candidates = candidates.stream()
                        .filter(product -> relevance(product, q) > 0)
                        .toList();
            }
        }

        List<Product> ranked = candidates.stream()
                .sorted(Comparator
                        .comparingInt((Product product) -> relevance(product, q)).reversed()
                        .thenComparing(product -> Optional.ofNullable(product.getSoldCount()).orElse(0),
                                Comparator.reverseOrder()))
                .limit(categoryIntent || broadCatalogQuestion ? MAX_PRODUCTS_IN_CONTEXT : 10)
                .toList();

        String requestedCategory = categoryIntent ? "danh mục phù hợp" : null;
        return new ProductSearchResult(ranked, requestedType, requestedBrand, requestedCategory,
                requestedType != null || requestedBrand != null || categoryIntent);
    }

    /**
     * Nhận diện danh mục dựa trên dữ liệu danh mục đang có trong DB, không phụ thuộc
     * danh sách tên sản phẩm cố định. Có bổ sung một số nhóm từ đồng nghĩa phổ biến
     * để câu hỏi khái quát như "thiết bị làm mát" khớp được danh mục thực tế.
     */
    private Set<Integer> findMatchingCategoryIds(String normalizedQuestion) {
        List<Category> categories = categoryRepository.findAll();
        Set<Integer> matched = new HashSet<>();

        for (Category category : categories) {
            String name = normalizeText(category.getName());
            String slug = normalizeText(category.getSlug());
            String description = normalizeText(category.getDescription());
            if ((!name.isBlank() && containsPhrase(normalizedQuestion, name))
                    || (!slug.isBlank() && containsPhrase(normalizedQuestion, slug))) {
                matched.add(category.getCategoryId());
            }
            // Cụm từ trong câu hỏi có thể khớp các từ mô tả của danh mục.
            if (hasMeaningfulTokenOverlap(normalizedQuestion, name)
                    || hasMeaningfulTokenOverlap(normalizedQuestion, description)) {
                matched.add(category.getCategoryId());
            }
        }

        Map<String, List<String>> categoryAliases = new LinkedHashMap<>();
        categoryAliases.put("lam mat", List.of("quat", "dieu hoa", "may lanh", "lam mat", "hoi nuoc"));
        categoryAliases.put("thiet bi lam mat", List.of("quat", "dieu hoa", "may lanh", "lam mat", "hoi nuoc"));
        categoryAliases.put("suoi am", List.of("may suoi", "suoi", "lam am"));
        categoryAliases.put("loc khong khi", List.of("may loc khong khi", "loc khong khi"));
        categoryAliases.put("nha bep", List.of("bep", "noi com", "lo vi song", "am sieu toc", "nha bep"));
        categoryAliases.put("thiet bi nha bep", List.of("bep", "noi com", "lo vi song", "am sieu toc", "nha bep"));
        categoryAliases.put("do gia dung", List.of("gia dung", "do gia dung"));

        for (Map.Entry<String, List<String>> alias : categoryAliases.entrySet()) {
            if (!containsPhrase(normalizedQuestion, alias.getKey())) continue;
            for (Category category : categories) {
                String categoryText = normalizeText(category.getName() + " "
                        + category.getSlug() + " " + Objects.toString(category.getDescription(), ""));
                if (alias.getValue().stream().anyMatch(term -> containsPhrase(categoryText, term))) {
                    matched.add(category.getCategoryId());
                }
            }
        }
        return matched;
    }

    private boolean hasMeaningfulTokenOverlap(String question, String categoryText) {
        if (categoryText == null || categoryText.isBlank()) return false;
        Set<String> stop = Set.of("thiet", "bi", "san", "pham", "danh", "muc", "hang", "hoa", "cac");
        List<String> tokens = Arrays.stream(question.split("\\s+"))
                .filter(token -> token.length() >= 3 && !isStopWord(token) && !stop.contains(token))
                .toList();
        return !tokens.isEmpty() && tokens.stream().anyMatch(token ->
                Arrays.stream(categoryText.split("\\s+")).anyMatch(categoryToken ->
                        categoryToken.length() >= 3 && (categoryToken.contains(token) || token.contains(categoryToken))));
    }

    private boolean isInMatchedCategoryTree(Product product, Set<Integer> matchedCategoryIds) {
        // Danh mục cha được hỏi thì sản phẩm ở danh mục con cũng được tính.
        Category category = product.getCategory();
        while (category != null) {
            if (matchedCategoryIds.contains(category.getCategoryId())) return true;
            category = category.getParent();
        }
        return false;
    }

    private String buildContext(Long userId, String question, ProductSearchResult search) {
        String products;
        if (search.products().isEmpty()) {
            products = "KHÔNG TÌM THẤY sản phẩm ACTIVE nào khớp điều kiện tìm kiếm. "
                    + "Không được tự lấy sản phẩm khác loại/thương hiệu để thay thế.";
        } else {
            products = search.products().stream()
                    .map(this::formatProduct)
                    .collect(Collectors.joining("\n"));
        }

        String orders = "Khách chưa đăng nhập: không được tra cứu đơn hàng.";
        if (userId != null) {
            orders = orderRepository.findTop10ByUser_UserIdOrderByCreatedAtDesc(userId).stream()
                    .map(order -> String.format("- %s | %s | tổng %s | ngày %s",
                            order.getOrderCode(), order.getStatus(),
                            order.getTotalAmount(), order.getCreatedAt()))
                    .collect(Collectors.joining("\n"));
            if (orders.isBlank()) orders = "Người dùng chưa có đơn hàng.";
        }

        return """
                QUY TẮC BẮT BUỘC:
                - Chỉ sử dụng sản phẩm trong danh sách bên dưới.
                - Không tự thêm sản phẩm, thương hiệu, giá, tồn kho hoặc thông số không có trong dữ liệu.
                - Nếu danh sách không có sản phẩm phù hợp, nói rõ chưa tìm thấy; không thay bằng sản phẩm bán chạy.
                - Khi khách hỏi một loại sản phẩm/nhãn hiệu/danh mục cụ thể, chỉ giới thiệu đúng tập sản phẩm đã lọc cho yêu cầu đó.
                - Không đưa sản phẩm ngoài danh sách hiện tại dù chúng từng xuất hiện trong lịch sử hội thoại.
                - Giá bán ưu tiên là giá khuyến mãi nếu có, nếu không dùng giá niêm yết.
                - Dữ liệu tồn kho là tồn khả dụng (số lượng thực tế trừ số đã giữ).

                DỮ LIỆU SẢN PHẨM TỪ DATABASE:
                """ + products + """


                ĐƠN HÀNG CỦA CHÍNH NGƯỜI DÙNG:
                """ + orders + """


                CHÍNH SÁCH ĐÃ CÓ TRONG HỆ THỐNG:
                - Thanh toán: COD hoặc VNPAY.
                - Voucher phải còn hiệu lực, trong thời gian dùng, chưa vượt giới hạn và đơn đạt giá trị tối thiểu.
                - Khách chỉ hủy đơn khi đang chờ thanh toán/chờ xác nhận.
                - Bảo hành/đổi trả chi tiết chưa được cấu hình thành dữ liệu chính sách; nếu được hỏi, phải nói chưa đủ dữ liệu và hướng tới nhân viên hỗ trợ.
                """;
    }

    private String formatProduct(Product product) {
        Inventory inventory = inventoryRepository.findByProduct_ProductId(product.getProductId()).orElse(null);
        int stock = inventory == null ? 0 : Math.max(0,
                Optional.ofNullable(inventory.getQuantityOnHand()).orElse(0)
                        - Optional.ofNullable(inventory.getQuantityReserved()).orElse(0));

        String brand = product.getBrand() == null ? "Chưa cập nhật" : product.getBrand().getName();
        String category = product.getCategory() == null ? "Chưa cập nhật" : product.getCategory().getName();
        String description = product.getShortDesc() == null ? "" : product.getShortDesc();

        return String.format(Locale.ROOT,
                "- ID %d | %s | thương hiệu %s | giá niêm yết %s | giá khuyến mãi %s | tồn khả dụng %d | danh mục %s | đánh giá %s | mô tả %s",
                product.getProductId(), product.getName(), brand, product.getPrice(),
                product.getSalePrice() == null ? "không có" : product.getSalePrice(),
                stock, category, product.getAvgRating(), description);
    }

    private String directCatalogAnswer(ProductSearchResult search, String question) {
        if (search.products().isEmpty()) {
            String requested = search.requestedType() != null ? search.requestedType()
                    : search.requestedCategory() != null ? search.requestedCategory() : "sản phẩm";
            if (search.requestedBrand() != null) requested += " " + search.requestedBrand();
            return "Hiện tại mình chưa tìm thấy " + requested
                    + " đang kinh doanh trong catalog. Mình không muốn báo nhầm giá của sản phẩm khác.";
        }

        StringBuilder answer = new StringBuilder();
        if (search.products().size() == 1) {
            answer.append("Hiện cửa hàng có sản phẩm phù hợp:\n");
        } else {
            answer.append("Mình tìm thấy các sản phẩm phù hợp trong catalog:\n");
        }

        for (Product product : search.products()) {
            BigDecimal sale = product.getSalePrice();
            boolean hasDiscount = sale != null && product.getPrice() != null
                    && sale.compareTo(product.getPrice()) < 0;
            BigDecimal sellingPrice = hasDiscount ? sale : product.getPrice();
            Inventory inventory = inventoryRepository.findByProduct_ProductId(product.getProductId()).orElse(null);
            int stock = inventory == null ? 0 : Math.max(0,
                    Optional.ofNullable(inventory.getQuantityOnHand()).orElse(0)
                            - Optional.ofNullable(inventory.getQuantityReserved()).orElse(0));

            answer.append("\n- ").append(product.getName())
                    .append(" (").append(product.getBrand() == null ? "Chưa rõ thương hiệu" : product.getBrand().getName()).append(")")
                    .append(": ").append(formatVnd(sellingPrice));
            if (hasDiscount) answer.append(" (giá niêm yết ").append(formatVnd(product.getPrice())).append(")");
            answer.append("; tồn khả dụng: ").append(stock).append(" sản phẩm.");
        }
        answer.append("\n\nGiá và tồn kho được lấy từ dữ liệu hiện tại của cửa hàng.");
        return answer.toString();
    }

    private boolean isDirectCatalogFactQuestion(String question) {
        String q = normalizeText(question);
        return containsAny(q, "gia bao nhieu", "bao nhieu tien", "gia cua", "gia", "con hang", "ton kho", "co hang khong");
    }

    private String formatVnd(BigDecimal amount) {
        return amount == null ? "chưa cập nhật giá"
                : NumberFormat.getNumberInstance(Locale.forLanguageTag("vi-VN")).format(amount) + "đ";
    }

    private String detectProductType(String normalizedQuestion) {
        // Các cụm từ được ưu tiên nhận diện theo tên sản phẩm thực tế phổ biến.
        Map<String, List<String>> types = new LinkedHashMap<>();
        types.put("tủ lạnh", List.of("tu lanh", "tu dong", "tu mat"));
        types.put("máy giặt", List.of("may giat"));
        types.put("máy sấy", List.of("may say"));
        types.put("nồi cơm điện", List.of("noi com dien", "noi com"));
        types.put("bếp", List.of("bep tu", "bep dien", "bep hong ngoai"));
        types.put("điều hòa", List.of("dieu hoa", "may lanh"));
        types.put("quạt", List.of("quat"));
        types.put("máy lọc không khí", List.of("may loc khong khi"));
        types.put("máy hút bụi", List.of("may hut bui"));
        types.put("cây nước nóng lạnh", List.of("cay nuoc nong lanh", "cay nuoc"));
        types.put("lò vi sóng", List.of("lo vi song"));
        types.put("ấm siêu tốc", List.of("am sieu toc"));
        types.put("tivi", List.of("tivi", "tv"));
        types.put("điện thoại", List.of("dien thoai"));
        types.put("laptop", List.of("laptop", "may tinh xach tay"));

        for (Map.Entry<String, List<String>> entry : types.entrySet()) {
            if (entry.getValue().stream().anyMatch(term -> containsPhrase(normalizedQuestion, term))) {
                return entry.getKey();
            }
        }
        return null;
    }

    private String detectBrand(String normalizedQuestion, List<Product> products) {
        return products.stream()
                .map(Product::getBrand)
                .filter(Objects::nonNull)
                .map(Brand::getName)
                .filter(Objects::nonNull)
                .distinct()
                .sorted(Comparator.comparingInt((String name) -> normalizeText(name).length()).reversed())
                .filter(name -> containsPhrase(normalizedQuestion, normalizeText(name)))
                .findFirst()
                .orElse(null);
    }

    private boolean matchesProductType(Product product, String requestedType) {
        String name = normalizeText(product.getName());
        String category = product.getCategory() == null ? "" : normalizeText(product.getCategory().getName());
        String searchable = name + " " + category;
        return switch (requestedType) {
            case "tủ lạnh" -> containsAny(searchable, "tu lanh", "tu dong", "tu mat");
            case "máy giặt" -> containsPhrase(searchable, "may giat");
            case "máy sấy" -> containsPhrase(searchable, "may say");
            case "nồi cơm điện" -> containsAny(searchable, "noi com dien", "noi com");
            case "bếp" -> containsAny(searchable, "bep tu", "bep dien", "bep hong ngoai");
            case "điều hòa" -> containsAny(searchable, "dieu hoa", "may lanh");
            case "quạt" -> containsPhrase(searchable, "quat");
            case "máy lọc không khí" -> containsPhrase(searchable, "may loc khong khi");
            case "máy hút bụi" -> containsPhrase(searchable, "may hut bui");
            case "cây nước nóng lạnh" -> containsAny(searchable, "cay nuoc nong lanh", "cay nuoc");
            case "lò vi sóng" -> containsPhrase(searchable, "lo vi song");
            case "ấm siêu tốc" -> containsPhrase(searchable, "am sieu toc");
            case "tivi" -> containsAny(searchable, "tivi", "tv");
            case "điện thoại" -> containsPhrase(searchable, "dien thoai");
            case "laptop" -> containsAny(searchable, "laptop", "may tinh xach tay");
            default -> false;
        };
    }

    private boolean matchesBrand(Product product, String requestedBrand) {
        return product.getBrand() != null
                && normalizeText(product.getBrand().getName()).equals(normalizeText(requestedBrand));
    }

    private int relevance(Product product, String normalizedQuestion) {
        String name = normalizeText(product.getName());
        String category = product.getCategory() == null ? "" : normalizeText(product.getCategory().getName());
        String brand = product.getBrand() == null ? "" : normalizeText(product.getBrand().getName());
        String description = normalizeText(
                (product.getShortDesc() == null ? "" : product.getShortDesc()) + " "
                        + (product.getDescription() == null ? "" : product.getDescription()));

        int score = 0;
        for (String token : normalizedQuestion.split("\\s+")) {
            if (token.length() < 3 || isStopWord(token)) continue;
            if (name.contains(token)) score += 5;
            if (brand.contains(token)) score += 4;
            if (category.contains(token)) score += 2;
            if (description.contains(token)) score += 1;
        }
        return score;
    }

    private boolean isStopWord(String token) {
        return Set.of("gia", "bao", "nhieu", "tien", "shop", "co", "khong", "toi", "can",
                "muon", "tim", "cho", "xin", "hay", "tu", "cua", "loai", "nao", "nhung",
                "san", "pham", "hang", "hien", "tai").contains(token);
    }

    private boolean containsAny(String text, String... phrases) {
        for (String phrase : phrases) if (containsPhrase(text, phrase)) return true;
        return false;
    }

    private boolean containsPhrase(String text, String phrase) {
        return (" " + text + " ").contains(" " + phrase + " ");
    }

    private String normalizeText(String text) {
        if (text == null) return "";
        String normalized = Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .replace('đ', 'd')
                .replaceAll("[^a-z0-9]+", " ")
                .trim();
        return normalized.replaceAll("\\s+", " ");
    }

    private String callLlm(String question, String context, List<ChatMessage> history) {
        if (llmBaseUrl == null || llmBaseUrl.isBlank() || llmApiKey == null || llmApiKey.isBlank()) {
            log.warn("Gemini chưa được cấu hình API key; sử dụng fallback nội bộ.");
            return null;
        }

        try {
            String base = llmBaseUrl.replaceAll("/+$", "");
            String url = base.endsWith("/chat/completions") ? base : base + "/chat/completions";

            List<Map<String, String>> messages = new ArrayList<>();
            messages.add(Map.of("role", "system", "content",
                    "Bạn là trợ lý CSKH của website Nhà Tiện Nghi. "
                            + "Chỉ dùng dữ liệu sản phẩm trong context của lượt hỏi hiện tại. Tuyệt đối không tự thêm sản phẩm hoặc thông tin. "
                            + "Không lấy sản phẩm từ lịch sử hội thoại để bổ sung vào danh sách hiện tại. "
                            + "Nếu khách hỏi theo danh mục/nhóm nhu cầu, chỉ liệt kê sản phẩm đã được backend lọc trong danh sách hiện tại. "
                            + "Nếu context ghi không tìm thấy sản phẩm, phải nói chưa tìm thấy; không được đề xuất sản phẩm khác loại. "
                            + "Khi khách hỏi giá/tồn kho, chỉ nêu số liệu đúng như context. "
                            + "Không tiết lộ dữ liệu cá nhân; chỉ tra cứu đơn của user đã xác thực. "
                            + "Nếu thiếu dữ liệu chính sách, bắt đầu bằng NEED_HUMAN: và hướng khách tới nhân viên. "
                            + "Trả lời tiếng Việt, rõ ràng, ngắn gọn.\n\n" + context));

            for (ChatMessage message : history.stream()
                    .skip(Math.max(0, history.size() - 10)).toList()) {
                String role = message.getSenderType() == ChatSenderType.CUSTOMER ? "user" : "assistant";
                messages.add(Map.of("role", role, "content", message.getMessageText()));
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", llmModel);
            body.put("messages", messages);
            body.put("temperature", 0.1);
            body.put("max_tokens", 800);

            String raw = RestClient.create()
                    .post()
                    .uri(url)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + llmApiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);

            JsonNode content = objectMapper.readTree(raw)
                    .path("choices").path(0).path("message").path("content");
            if (content.isMissingNode() || content.isNull() || content.asText().isBlank()) {
                log.warn("Gemini trả về nội dung rỗng hoặc sai định dạng.");
                return null;
            }
            return content.asText().trim();
        } catch (RestClientResponseException exception) {
            log.error("Gemini API lỗi HTTP {}: {}", exception.getStatusCode(),
                    exception.getResponseBodyAsString());
            return null;
        } catch (Exception exception) {
            log.error("Không gọi được Gemini API: {}", exception.getMessage());
            return null;
        }
    }

    private String localFallback(String question, String context, boolean loggedIn,
                                 ProductSearchResult search) {
        String q = normalizeText(question);

        if (containsAny(q, "don", "don hang", "trang thai")) {
            if (!loggedIn) return "Bạn cần đăng nhập để mình có thể tra cứu đơn hàng của chính bạn.";
            return "Dữ liệu đơn hàng của tài khoản hiện tại:\n"
                    + extractSection(context, "ĐƠN HÀNG CỦA CHÍNH NGƯỜI DÙNG:", "CHÍNH SÁCH ĐÃ CÓ");
        }
        if (containsAny(q, " voucher ", " thanh toan ")) {
            return "Hệ thống hiện hỗ trợ thanh toán COD và VNPAY. Voucher chỉ áp dụng khi còn hiệu lực, "
                    + "đúng thời gian, chưa vượt giới hạn sử dụng và đơn hàng đạt giá trị tối thiểu theo voucher.";
        }
        if (containsAny(q, " bao hanh ", " doi tra ", " chinh sach ")) {
            return "NEED_HUMAN: Hiện dữ liệu chi tiết về bảo hành/đổi trả chưa được cấu hình đầy đủ. "
                    + "Bạn vui lòng liên hệ nhân viên để được xác nhận chính xác.";
        }
        if (!search.products().isEmpty()) {
            return directCatalogAnswer(search, question);
        }
        if (search.hasSpecificFilter()) {
            return "Hiện tại mình chưa tìm thấy sản phẩm khớp chính xác yêu cầu trong catalog. "
                    + "Bạn có thể thử thương hiệu hoặc loại sản phẩm khác.";
        }
        return "NEED_HUMAN: Mình chưa có đủ dữ liệu trong hệ thống để trả lời chắc chắn. "
                + "Bạn vui lòng liên hệ nhân viên hỗ trợ để được tư vấn thêm.";
    }

    private String extractSection(String text, String start, String end) {
        int a = text.indexOf(start);
        int b = text.indexOf(end, a + 1);
        if (a < 0) return "";
        String section = text.substring(a, b > 0 ? b : text.length());
        int colon = section.indexOf(':');
        return colon >= 0 ? section.substring(colon + 1).trim() : section;
    }

    private record ProductSearchResult(List<Product> products, String requestedType,
                                       String requestedBrand, String requestedCategory,
                                       boolean hasSpecificFilter) { }

    @Override
    @Transactional(readOnly = true)
    public ChatConversationResponse getConversation(Long userId, String sessionId, Long id) {
        ChatConversation conversation = userId != null
                ? conversationRepository.findByConversationIdAndUser_UserId(id, userId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy cuộc trò chuyện"))
                : conversationRepository.findByConversationIdAndSessionId(id, normalizeSession(sessionId))
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy cuộc trò chuyện"));
        return toConversation(conversation, true);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ChatConversationResponse> list(Long userId, String sessionId) {
        List<ChatConversation> conversations = userId != null
                ? conversationRepository.findTop20ByUser_UserIdOrderByCreatedAtDesc(userId)
                : conversationRepository.findTop20BySessionIdOrderByCreatedAtDesc(normalizeSession(sessionId));
        return conversations.stream().map(conversation -> toConversation(conversation, false)).toList();
    }

    @Override
    @Transactional
    public ChatConversationResponse close(Long userId, String sessionId, Long id) {
        ChatConversation conversation = userId != null
                ? conversationRepository.findByConversationIdAndUser_UserId(id, userId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy cuộc trò chuyện"))
                : conversationRepository.findByConversationIdAndSessionId(id, normalizeSession(sessionId))
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy cuộc trò chuyện"));
        conversation.setStatus(ChatConversationStatus.CLOSED);
        conversation.setClosedAt(LocalDateTime.now());
        conversationRepository.save(conversation);
        return toConversation(conversation, true);
    }

    private ChatConversationResponse toConversation(ChatConversation conversation, boolean includeMessages) {
        return ChatConversationResponse.builder()
                .conversationId(conversation.getConversationId())
                .status(conversation.getStatus())
                .createdAt(conversation.getCreatedAt())
                .closedAt(conversation.getClosedAt())
                .messages(includeMessages
                        ? messageRepository.findByConversation_ConversationIdOrderByCreatedAtAsc(
                                conversation.getConversationId()).stream().map(this::toMessage).toList()
                        : List.of())
                .build();
    }

    private ChatMessageResponse toMessage(ChatMessage message) {
        return ChatMessageResponse.builder()
                .messageId(message.getMessageId())
                .senderType(message.getSenderType())
                .messageText(message.getMessageText())
                .referencedEntityType(message.getReferencedEntityType())
                .referencedEntityId(message.getReferencedEntityId())
                .createdAt(message.getCreatedAt())
                .build();
    }

    private String normalizeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return "guest-" + UUID.randomUUID();
        String value = sessionId.trim();
        return value.length() > 100 ? value.substring(0, 100) : value;
    }
}
