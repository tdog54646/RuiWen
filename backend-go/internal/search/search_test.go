package search

import (
	"encoding/base64"
	"testing"
	"time"
)

func TestEscapeLikeTreatsWildcardsAndEscapeLiterally(t *testing.T) {
	if got := EscapeLike(`50%_!`); got != `50!%!_!!` {
		t.Fatalf("EscapeLike() = %q", got)
	}
}

func TestCursorRoundTripIsBoundToQueryAndTags(t *testing.T) {
	wantTime := time.Date(2026, 9, 17, 9, 30, 15, 123000000, time.UTC)
	raw, err := EncodeCursor("中文 search", []string{"go", "后端"}, wantTime, 18446744073709551610)
	if err != nil {
		t.Fatalf("EncodeCursor() error: %v", err)
	}

	got, err := DecodeCursor(raw, "中文 search", []string{"go", "后端"})
	if err != nil {
		t.Fatalf("DecodeCursor() error: %v", err)
	}
	if !got.PublishTime.Equal(wantTime) || got.ID != 18446744073709551610 {
		t.Fatalf("DecodeCursor() = %#v", got)
	}
	if _, err := DecodeCursor(raw, "different", []string{"go", "后端"}); err == nil {
		t.Fatal("DecodeCursor() accepted cursor from another query")
	}
	if _, err := DecodeCursor(raw, "中文 search", []string{"后端", "go"}); err == nil {
		t.Fatal("DecodeCursor() accepted cursor from another tag selection")
	}
}

func TestCursorRejectsLegacyElasticsearchEncoding(t *testing.T) {
	legacy := base64.RawURLEncoding.EncodeToString([]byte("12.5,2026-09-17T09:30:00Z,4,9,123"))
	if _, err := DecodeCursor(legacy, "go", nil); err == nil {
		t.Fatal("DecodeCursor() accepted legacy Elasticsearch cursor")
	}
}

func TestNormalizeParamsEnforcesBoundaries(t *testing.T) {
	if _, err := NormalizeParams("", "20", "", ""); err == nil {
		t.Fatal("empty q accepted")
	}
	if _, err := NormalizeParams(string(make([]rune, 201)), "20", "", ""); err == nil {
		t.Fatal("201-rune q accepted")
	}
	if _, err := NormalizeParams("go", "51", "", ""); err == nil {
		t.Fatal("size=51 accepted")
	}
	got, err := NormalizeParams("  go  ", "", " java, go,java ,,", "")
	if err != nil {
		t.Fatalf("NormalizeParams() error: %v", err)
	}
	if got.Text != "go" || got.Size != 20 || len(got.Tags) != 2 || got.Tags[0] != "java" || got.Tags[1] != "go" {
		t.Fatalf("NormalizeParams() = %#v", got)
	}
}

func TestPlainSnippetNeverReturnsHTML(t *testing.T) {
	got := PlainSnippet("<p>Hello <strong>world</strong></p><script>alert(1)</script>", 100)
	if got != "Hello world alert(1)" {
		t.Fatalf("PlainSnippet() = %q", got)
	}
}
