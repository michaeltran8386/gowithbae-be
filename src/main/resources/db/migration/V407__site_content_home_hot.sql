-- Khu vực "Đang hot" ở trang chủ do quản trị viên chỉnh: tiêu đề, cụm từ theo mùa và tối đa 4 địa điểm nổi bật.
ALTER TABLE site_content DROP CONSTRAINT IF EXISTS site_content_key_check;
ALTER TABLE site_content ADD CONSTRAINT site_content_key_check
    CHECK (key IN ('homeHero','homeBanner','faq','terms','privacy','contact','footer','homeHot'));

INSERT INTO site_content (key, value) VALUES
    ('homeHot', '{"title": "Đang hot", "tagline": "", "placeIds": []}')
ON CONFLICT (key) DO NOTHING;
