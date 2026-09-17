package search

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"html"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

const cursorVersion = 1

var htmlTagPattern = regexp.MustCompile(`(?s)<[^>]*>`)

type Params struct {
	Text  string
	Size  int
	Tags  []string
	After string
}

type Cursor struct {
	PublishTime time.Time
	ID          uint64
}

type cursorEnvelope struct {
	Version     int    `json:"v"`
	Binding     string `json:"b"`
	PublishTime string `json:"publishedAt"`
	ID          string `json:"id"`
}

func EscapeLike(value string) string {
	value = strings.ReplaceAll(value, "!", "!!")
	value = strings.ReplaceAll(value, "%", "!%")
	return strings.ReplaceAll(value, "_", "!_")
}

func NormalizeParams(text, sizeRaw, tagsRaw, after string) (Params, error) {
	text = strings.TrimSpace(text)
	if text == "" {
		return Params{}, errors.New("q is required")
	}
	if utf8.RuneCountInString(text) > 200 {
		return Params{}, errors.New("q must be at most 200 characters")
	}
	size := 20
	if strings.TrimSpace(sizeRaw) != "" {
		parsed, err := strconv.Atoi(sizeRaw)
		if err != nil || parsed < 1 || parsed > 50 {
			return Params{}, errors.New("size must be between 1 and 50")
		}
		size = parsed
	}
	tags := normalizeTags(tagsRaw)
	if after != "" {
		if _, err := DecodeCursor(after, text, tags); err != nil {
			return Params{}, err
		}
	}
	return Params{Text: text, Size: size, Tags: tags, After: after}, nil
}

func normalizeTags(raw string) []string {
	seen := make(map[string]struct{})
	tags := make([]string, 0)
	for _, part := range strings.Split(raw, ",") {
		tag := strings.TrimSpace(part)
		if tag == "" {
			continue
		}
		if _, ok := seen[tag]; ok {
			continue
		}
		seen[tag] = struct{}{}
		tags = append(tags, tag)
	}
	return tags
}

func EncodeCursor(query string, tags []string, publishedAt time.Time, id uint64) (string, error) {
	payload := cursorEnvelope{
		Version:     cursorVersion,
		Binding:     cursorBinding(query, tags),
		PublishTime: publishedAt.UTC().Format(time.RFC3339Nano),
		ID:          strconv.FormatUint(id, 10),
	}
	raw, err := json.Marshal(payload)
	if err != nil {
		return "", fmt.Errorf("encode cursor: %w", err)
	}
	return base64.RawURLEncoding.EncodeToString(raw), nil
}

func DecodeCursor(raw, query string, tags []string) (Cursor, error) {
	decoded, err := base64.RawURLEncoding.DecodeString(raw)
	if err != nil {
		return Cursor{}, errors.New("invalid or expired search cursor")
	}
	var payload cursorEnvelope
	if err := json.Unmarshal(decoded, &payload); err != nil || payload.Version != cursorVersion || payload.Binding != cursorBinding(query, tags) {
		return Cursor{}, errors.New("invalid or expired search cursor")
	}
	publishedAt, err := time.Parse(time.RFC3339Nano, payload.PublishTime)
	if err != nil {
		return Cursor{}, errors.New("invalid or expired search cursor")
	}
	id, err := strconv.ParseUint(payload.ID, 10, 64)
	if err != nil || id == 0 {
		return Cursor{}, errors.New("invalid or expired search cursor")
	}
	return Cursor{PublishTime: publishedAt, ID: id}, nil
}

func cursorBinding(query string, tags []string) string {
	h := sha256.New()
	_, _ = h.Write([]byte(strings.TrimSpace(query)))
	for _, tag := range tags {
		_, _ = h.Write([]byte{0})
		_, _ = h.Write([]byte(tag))
	}
	return hex.EncodeToString(h.Sum(nil))
}

func PlainSnippet(value string, maxRunes int) string {
	plain := html.UnescapeString(htmlTagPattern.ReplaceAllString(value, " "))
	plain = strings.NewReplacer("<", " ", ">", " ").Replace(plain)
	plain = strings.Join(strings.Fields(plain), " ")
	if maxRunes <= 0 {
		return ""
	}
	runes := []rune(plain)
	if len(runes) <= maxRunes {
		return plain
	}
	return strings.TrimSpace(string(runes[:maxRunes]))
}
