package vn.gowithbae.content;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import vn.gowithbae.api.model.AdminSiteContent;
import vn.gowithbae.api.model.SiteContent;
import vn.gowithbae.api.model.SiteContentContact;
import vn.gowithbae.api.model.SiteContentFaqInner;
import vn.gowithbae.api.model.SiteContentFooter;
import vn.gowithbae.api.model.SiteContentHomeBanner;
import vn.gowithbae.api.model.SiteContentHomeHero;
import vn.gowithbae.api.model.SiteContentHomeHot;
import vn.gowithbae.api.model.PlaceCard;
import vn.gowithbae.api.model.SiteContentPrivacy;
import vn.gowithbae.api.model.SiteContentTerms;
import vn.gowithbae.common.web.Problems;
import vn.gowithbae.platform.AuditService;
import vn.gowithbae.platform.PlaceQueryService;

/**
 * Nội dung trang tĩnh: mỗi mục (homeHero, homeBanner, faq, terms, privacy, contact, footer, homeHot) là một dòng jsonb
 * trong {@code site_content}. Quản trị viên thay toàn bộ; audit chỉ ghi tên các mục đã đổi, không ghi nội dung.
 */
@Service
public class SiteContentService {

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final AuditService audit;
    private final PlaceQueryService places;

    static final String DEFAULT_HOT_TITLE = "Đang hot";
    static final int MAX_HOT_PLACES = 4;

    public SiteContentService(JdbcClient jdbc, ObjectMapper json, AuditService audit, PlaceQueryService places) {
        this.jdbc = jdbc;
        this.json = json;
        this.audit = audit;
        this.places = places;
    }

    private record Row(String value, OffsetDateTime updatedAt, UUID updatedBy) {
    }

    private Map<String, Row> rows() {
        Map<String, Row> rows = new HashMap<>();
        jdbc.sql("SELECT key, value::text AS value, updated_at, updated_by FROM site_content")
                .query(rs -> {
                    rows.put(rs.getString("key"), new Row(rs.getString("value"),
                            rs.getObject("updated_at", OffsetDateTime.class), rs.getObject("updated_by", UUID.class)));
                });
        return rows;
    }

    @Transactional(readOnly = true)
    public SiteContent current() {
        Map<String, Row> r = rows();
        return new SiteContent(
                read(r, "homeHero", SiteContentHomeHero.class, new SiteContentHomeHero("", "")),
                read(r, "homeBanner", SiteContentHomeBanner.class, new SiteContentHomeBanner(false, "")),
                readFaq(r),
                read(r, "terms", SiteContentTerms.class, new SiteContentTerms("")),
                read(r, "privacy", SiteContentPrivacy.class, new SiteContentPrivacy("")),
                read(r, "contact", SiteContentContact.class, new SiteContentContact()),
                read(r, "footer", SiteContentFooter.class, new SiteContentFooter("")))
                .homeHot(readHot(r));
    }

    @Transactional(readOnly = true)
    public AdminSiteContent currentForAdmin() {
        Map<String, Row> r = rows();
        SiteContent c = current();
        Row latest = r.values().stream().filter(row -> row.updatedAt() != null)
                .max((a, b) -> a.updatedAt().compareTo(b.updatedAt())).orElse(null);
        return new AdminSiteContent(c.getHomeHero(), c.getHomeBanner(), c.getFaq(), c.getTerms(), c.getPrivacy(),
                c.getContact(), c.getFooter())
                .homeHot(c.getHomeHot())
                .updatedAt(latest == null ? null : latest.updatedAt())
                .updatedBy(latest == null ? null : latest.updatedBy());
    }

    /** Thay toàn bộ; chỉ ghi các mục có thay đổi. Link banner phải là http(s) hoặc đường dẫn nội bộ bắt đầu bằng "/". */
    @Transactional
    public AdminSiteContent replace(SiteContent next, UUID actor) {
        String link = next.getHomeBanner().getLinkUrl();
        if (link != null && !link.isBlank() && !(link.startsWith("/") || link.startsWith("https://") || link.startsWith("http://"))) {
            throw Problems.badRequest("Link banner không hợp lệ",
                    List.of(Problems.fieldError("homeBanner.linkUrl", "Dùng http(s):// hoặc đường dẫn bắt đầu bằng /")));
        }
        if (next.getHomeBanner().getEnabled() && next.getHomeBanner().getText().isBlank()) {
            throw Problems.badRequest("Banner đang bật nhưng trống",
                    List.of(Problems.fieldError("homeBanner.text", "Nhập nội dung hoặc tắt banner")));
        }
        Map<String, Object> hot = next.getHomeHot() == null ? null : validateHot(next.getHomeHot());
        Map<String, Object> sections = new LinkedHashMap<>();
        sections.put("homeHero", next.getHomeHero());
        sections.put("homeBanner", next.getHomeBanner());
        sections.put("faq", next.getFaq());
        sections.put("terms", next.getTerms());
        sections.put("privacy", next.getPrivacy());
        sections.put("contact", next.getContact() == null ? new SiteContentContact() : next.getContact());
        sections.put("footer", next.getFooter());
        if (hot != null) {
            sections.put("homeHot", hot); // client cũ không gửi homeHot thì giữ nguyên
        }

        Map<String, Row> before = rows();
        List<String> changed = new ArrayList<>();
        sections.forEach((key, value) -> {
            String text = json.writeValueAsString(value);
            Row old = before.get(key);
            if (old != null && Objects.equals(json.readTree(old.value()), json.readTree(text))) {
                return;
            }
            jdbc.sql("""
                    INSERT INTO site_content(key, value, updated_by, updated_at) VALUES (:key, CAST(:value AS jsonb), :actor, now())
                    ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, updated_by = EXCLUDED.updated_by, updated_at = now()
                    """).param("key", key).param("value", text).param("actor", actor).update();
            changed.add(key);
        });
        if (!changed.isEmpty()) {
            audit.log(actor, "SITE_CONTENT_UPDATED", "site_content", null, null, Map.of("sections", changed), null);
        }
        return currentForAdmin();
    }

    /** Kiểm tra và chuẩn hóa mục "Đang hot"; chỉ lưu title, tagline, placeIds (places luôn dựng lại khi đọc). */
    private Map<String, Object> validateHot(SiteContentHomeHot hot) {
        String title = hot.getTitle() == null ? "" : hot.getTitle().trim();
        String tagline = hot.getTagline() == null ? "" : hot.getTagline().trim();
        List<UUID> ids = hot.getPlaceIds() == null ? List.of() : hot.getPlaceIds();
        if (title.isEmpty()) {
            throw Problems.badRequest("Thiếu tiêu đề khu vực Đang hot", List.of(Problems.fieldError("homeHot.title", "Bắt buộc")));
        }
        if (ids.size() > MAX_HOT_PLACES) {
            throw Problems.badRequest("Chọn tối đa " + MAX_HOT_PLACES + " địa điểm",
                    List.of(Problems.fieldError("homeHot.placeIds", "Tối đa " + MAX_HOT_PLACES + " địa điểm")));
        }
        if (new HashSet<>(ids).size() != ids.size() || ids.contains(null)) {
            throw Problems.badRequest("Địa điểm bị trùng", List.of(Problems.fieldError("homeHot.placeIds", "Mỗi địa điểm chỉ chọn một lần")));
        }
        for (UUID id : ids) {
            try {
                places.requirePublished(id);
            } catch (RuntimeException e) {
                throw Problems.badRequest("Địa điểm không còn hiển thị",
                        List.of(Problems.fieldError("homeHot.placeIds", "Địa điểm " + id + " không tồn tại hoặc chưa hiển thị")));
            }
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("title", title);
        value.put("tagline", tagline);
        value.put("placeIds", ids);
        return value;
    }

    /** Đọc mục "Đang hot" và gắn thẻ của các nơi còn hiển thị (nơi bị ẩn sau khi chọn thì bỏ qua). */
    private SiteContentHomeHot readHot(Map<String, Row> rows) {
        Row row = rows.get("homeHot");
        SiteContentHomeHot hot = row == null ? null : json.readValue(row.value(), SiteContentHomeHot.class);
        if (hot == null) {
            hot = new SiteContentHomeHot(DEFAULT_HOT_TITLE, "", new ArrayList<>());
        }
        List<UUID> ids = hot.getPlaceIds() == null ? new ArrayList<>() : hot.getPlaceIds();
        List<PlaceCard> cards = new ArrayList<>();
        for (UUID id : ids) {
            try {
                PlaceQueryService.SavedPlace saved = places.getSavedPlace(id);
                if (saved.available()) {
                    cards.add(saved.place());
                }
            } catch (RuntimeException ignored) {
                // nơi đã bị xóa: không hiện
            }
        }
        return hot.placeIds(ids).places(cards);
    }

    private <T> T read(Map<String, Row> rows, String key, Class<T> type, T fallback) {
        Row row = rows.get(key);
        return row == null ? fallback : json.readValue(row.value(), type);
    }

    private List<SiteContentFaqInner> readFaq(Map<String, Row> rows) {
        Row row = rows.get("faq");
        return row == null ? new ArrayList<>() : json.readValue(row.value(), new TypeReference<List<SiteContentFaqInner>>() {
        });
    }
}
