package search

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"strconv"
	"strings"
	"time"
)

type FeedItem struct {
	ID             string   `json:"id"`
	Title          string   `json:"title"`
	Description    string   `json:"description"`
	CoverImage     *string  `json:"coverImage"`
	Tags           []string `json:"tags"`
	AuthorAvatar   *string  `json:"authorAvatar"`
	AuthorNickname string   `json:"authorNickname"`
	TagJSON        *string  `json:"tagJson"`
	LikeCount      int64    `json:"likeCount"`
	FavoriteCount  int64    `json:"favoriteCount"`
	Liked          bool     `json:"liked"`
	Faved          bool     `json:"faved"`
	IsTop          *bool    `json:"isTop"`
	Visible        string   `json:"visible"`
	publishedAt    time.Time
	numericID      uint64
}

type Page struct {
	Items     []FeedItem `json:"items"`
	NextAfter *string    `json:"nextAfter"`
	HasMore   bool       `json:"hasMore"`
}

type Repository struct {
	db *sql.DB
}

func NewRepository(db *sql.DB) *Repository {
	return &Repository{db: db}
}

func (r *Repository) Search(ctx context.Context, params Params) (Page, error) {
	if params.Size < 1 || params.Size > 50 {
		return Page{}, errors.New("invalid search size")
	}
	pattern := "%" + EscapeLike(params.Text) + "%"
	query := strings.Builder{}
	query.WriteString(`SELECT CAST(p.id AS CHAR), COALESCE(p.title, ''), COALESCE(p.description, ''),
		COALESCE(CAST(p.img_urls AS CHAR), '[]'), COALESCE(CAST(p.tags AS CHAR), '[]'),
		u.avatar, u.nickname, CAST(u.tags_json AS CHAR), p.publish_time,
		CASE WHEN sd.content_sha256 IS NOT NULL AND p.content_sha256 IS NOT NULL
			AND sd.content_sha256 <=> p.content_sha256 THEN sd.body ELSE NULL END
	FROM know_posts p
	JOIN users u ON u.id = p.creator_id
	LEFT JOIN search_documents sd ON sd.post_id = p.id
	WHERE p.status = ? AND p.visible = ?
	AND (p.title LIKE ? ESCAPE '!' OR p.description LIKE ? ESCAPE '!'
		OR (sd.content_sha256 IS NOT NULL AND p.content_sha256 IS NOT NULL
			AND sd.content_sha256 <=> p.content_sha256 AND sd.body LIKE ? ESCAPE '!'))`)
	args := []any{"published", "public", pattern, pattern, pattern}
	if len(params.Tags) > 0 {
		query.WriteString(" AND (")
		for i, tag := range params.Tags {
			if i > 0 {
				query.WriteString(" OR ")
			}
			query.WriteString("JSON_CONTAINS(p.tags, JSON_QUOTE(?))")
			args = append(args, tag)
		}
		query.WriteString(")")
	}
	if params.After != "" {
		cursor, err := DecodeCursor(params.After, params.Text, params.Tags)
		if err != nil {
			return Page{}, err
		}
		query.WriteString(" AND (p.publish_time < ? OR (p.publish_time = ? AND p.id < ?))")
		args = append(args, cursor.PublishTime, cursor.PublishTime, strconv.FormatUint(cursor.ID, 10))
	}
	query.WriteString(" ORDER BY p.publish_time DESC, p.id DESC LIMIT ?")
	args = append(args, params.Size+1)

	rows, err := r.db.QueryContext(ctx, query.String(), args...)
	if err != nil {
		return Page{}, fmt.Errorf("query search documents: %w", err)
	}
	defer rows.Close()
	items := make([]FeedItem, 0, params.Size+1)
	for rows.Next() {
		var item FeedItem
		var imageJSON, tagsJSON string
		var avatar, authorTags, body sql.NullString
		if err := rows.Scan(&item.ID, &item.Title, &item.Description, &imageJSON, &tagsJSON,
			&avatar, &item.AuthorNickname, &authorTags, &item.publishedAt, &body); err != nil {
			return Page{}, fmt.Errorf("scan search result: %w", err)
		}
		id, err := strconv.ParseUint(item.ID, 10, 64)
		if err != nil {
			return Page{}, fmt.Errorf("invalid post id from database: %w", err)
		}
		item.numericID = id
		item.Tags = decodeStringArray(tagsJSON)
		item.CoverImage = firstString(decodeStringArray(imageJSON))
		if avatar.Valid {
			item.AuthorAvatar = &avatar.String
		}
		if authorTags.Valid {
			item.TagJSON = &authorTags.String
		}
		item.Description = PlainSnippet(item.Description, 180)
		if body.Valid {
			bodySnippet := PlainSnippet(body.String, 180)
			if item.Description == "" || strings.Contains(strings.ToLower(bodySnippet), strings.ToLower(params.Text)) {
				item.Description = bodySnippet
			}
		}
		item.Visible = "public"
		items = append(items, item)
	}
	if err := rows.Err(); err != nil {
		return Page{}, fmt.Errorf("iterate search results: %w", err)
	}
	hasMore := len(items) > params.Size
	if hasMore {
		items = items[:params.Size]
	}
	page := Page{Items: items, HasMore: hasMore}
	if hasMore && len(items) > 0 {
		last := items[len(items)-1]
		cursor, err := EncodeCursor(params.Text, params.Tags, last.publishedAt, last.numericID)
		if err != nil {
			return Page{}, err
		}
		page.NextAfter = &cursor
	}
	return page, nil
}

func (r *Repository) Suggest(ctx context.Context, prefix string, size int) ([]string, error) {
	if size < 1 || size > 20 {
		return nil, errors.New("invalid suggestion size")
	}
	rows, err := r.db.QueryContext(ctx, `SELECT DISTINCT p.title
		FROM know_posts p JOIN users u ON u.id = p.creator_id
		WHERE p.status = ? AND p.visible = ? AND p.title LIKE ? ESCAPE '!'
		ORDER BY p.title LIMIT ?`, "published", "public", EscapeLike(prefix)+"%", size)
	if err != nil {
		return nil, fmt.Errorf("query suggestions: %w", err)
	}
	defer rows.Close()
	items := make([]string, 0)
	for rows.Next() {
		var title string
		if err := rows.Scan(&title); err != nil {
			return nil, fmt.Errorf("scan suggestion: %w", err)
		}
		items = append(items, title)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate suggestions: %w", err)
	}
	return items, nil
}

func decodeStringArray(raw string) []string {
	items := make([]string, 0)
	if err := json.Unmarshal([]byte(raw), &items); err != nil {
		return []string{}
	}
	return items
}

func firstString(items []string) *string {
	if len(items) == 0 {
		return nil
	}
	return &items[0]
}
