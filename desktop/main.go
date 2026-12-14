// Athena Desk — the PC side of Athena (WakeCall).
// Reads the phone's live state and writes updates through the same Notion page the phone syncs with.
// Chat runs on Gemini (free tier) or Claude Haiku. One file, no install: it serves a small page on
// 127.0.0.1 and opens it in an Edge app window.
package main

import (
	"bytes"
	"crypto/rand"
	"embed"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"sync"
	"time"
)

const (
	Version = "1.1"
	Port    = 47815
	Mark    = "WAKECALL-UPDATE"
)

//go:embed ui.html favicon.png
var uiFS embed.FS

// ---------- config ----------

type Config struct {
	NotionKey  string `json:"notion_key"`
	NotionPage string `json:"notion_page"`
	ClaudeKey  string `json:"claude_key"`
	GeminiKey  string `json:"gemini_key"`
	Brain      string `json:"brain"` // "gemini" | "claude"
}

var (
	cfgMu   sync.Mutex
	cfg     Config
	cfgDir  string
	token   string
	lastHit = time.Now()
	hitMu   sync.Mutex
	pinged  bool
)

func loadConfig() {
	b, err := os.ReadFile(filepath.Join(cfgDir, "config.json"))
	if err == nil {
		_ = json.Unmarshal(b, &cfg)
	}
}

func saveConfig() error {
	b, _ := json.MarshalIndent(cfg, "", "  ")
	return os.WriteFile(filepath.Join(cfgDir, "config.json"), b, 0600)
}

func brain() string {
	cfgMu.Lock()
	defer cfgMu.Unlock()
	if cfg.Brain == "claude" && cfg.ClaudeKey != "" {
		return "claude"
	}
	if cfg.GeminiKey != "" {
		return "gemini"
	}
	if cfg.ClaudeKey != "" {
		return "claude"
	}
	return ""
}

// ---------- Notion ----------

var httpc = &http.Client{Timeout: 45 * time.Second}

func pageID(link string) string {
	hexRe := regexp.MustCompile(`[0-9a-fA-F]{32}`)
	all := hexRe.FindAllString(strings.ReplaceAll(link, "-", ""), -1)
	if len(all) == 0 {
		return ""
	}
	h := all[len(all)-1]
	return h[0:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:]
}

func notion(method, path string, body any) (map[string]any, error) {
	cfgMu.Lock()
	key := cfg.NotionKey
	cfgMu.Unlock()
	if key == "" {
		return nil, errors.New("Notion key not set — open Settings")
	}
	var rd io.Reader
	if body != nil {
		b, _ := json.Marshal(body)
		rd = bytes.NewReader(b)
	}
	req, _ := http.NewRequest(method, "https://api.notion.com/v1"+path, rd)
	req.Header.Set("Authorization", "Bearer "+key)
	req.Header.Set("Notion-Version", "2022-06-28")
	req.Header.Set("Content-Type", "application/json")
	resp, err := httpc.Do(req)
	if err != nil {
		return nil, fmt.Errorf("no connection to Notion (%v)", err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != 200 {
		switch resp.StatusCode {
		case 401:
			return nil, errors.New("Notion rejected the key — paste the integration token again (starts with ntn_)")
		case 404:
			return nil, errors.New("page not shared with the integration — in Notion: ••• → Connections → add it")
		}
		return nil, fmt.Errorf("Notion %d: %.160s", resp.StatusCode, string(raw))
	}
	var out map[string]any
	_ = json.Unmarshal(raw, &out)
	return out, nil
}

type blocks struct{ inbox, state string }

var (
	blkMu  sync.Mutex
	blkIDs blocks
)

// The phone puts two code blocks on the page: the first is the inbox, the second the live state.
func codeBlocks() (blocks, error) {
	blkMu.Lock()
	defer blkMu.Unlock()
	if blkIDs.inbox != "" {
		return blkIDs, nil
	}
	cfgMu.Lock()
	pid := pageID(cfg.NotionPage)
	cfgMu.Unlock()
	if pid == "" {
		return blocks{}, errors.New("WakeCall page link not set — open Settings")
	}
	res, err := notion("GET", "/blocks/"+pid+"/children?page_size=100", nil)
	if err != nil {
		return blocks{}, err
	}
	var ids []string
	if arr, ok := res["results"].([]any); ok {
		for _, x := range arr {
			m, _ := x.(map[string]any)
			if m["type"] == "code" {
				ids = append(ids, fmt.Sprint(m["id"]))
			}
		}
	}
	if len(ids) < 2 {
		return blocks{}, errors.New("the page has no inbox/live-state boxes yet — open the phone app once with Notion sync on")
	}
	blkIDs = blocks{ids[0], ids[1]}
	return blkIDs, nil
}

func blockText(id string) (string, error) {
	b, err := notion("GET", "/blocks/"+id, nil)
	if err != nil {
		return "", err
	}
	code, _ := b["code"].(map[string]any)
	rt, _ := code["rich_text"].([]any)
	var sb strings.Builder
	for _, x := range rt {
		m, _ := x.(map[string]any)
		sb.WriteString(fmt.Sprint(m["plain_text"]))
	}
	return sb.String(), nil
}

func setBlock(id, text string) error {
	var rt []map[string]any
	r := []rune(text)
	for i := 0; i < len(r); i += 1900 {
		j := i + 1900
		if j > len(r) {
			j = len(r)
		}
		rt = append(rt, map[string]any{"type": "text", "text": map[string]any{"content": string(r[i:j])}})
	}
	_, err := notion("PATCH", "/blocks/"+id, map[string]any{"code": map[string]any{"language": "plain text", "rich_text": rt}})
	return err
}

// ---------- state cache ----------

var (
	stMu     sync.Mutex
	stText   string
	stInbox  string
	stAt     time.Time
)

func state(force bool) (string, string, error) {
	stMu.Lock()
	defer stMu.Unlock()
	if mock := os.Getenv("ATHENA_MOCK_STATE"); mock != "" { // for testing the UI without Notion
		b, err := os.ReadFile(mock)
		return string(b), "✓ Tue 00:42 applied: Tasks: 6 (replaces the list)", err
	}
	if !force && stText != "" && time.Since(stAt) < 60*time.Second {
		return stText, stInbox, nil
	}
	b, err := codeBlocks()
	if err != nil {
		return "", "", err
	}
	s, err := blockText(b.state)
	if err != nil {
		return "", "", err
	}
	in, err := blockText(b.inbox)
	if err != nil {
		return "", "", err
	}
	stText, stInbox, stAt = s, in, time.Now()
	return s, in, nil
}

// ---------- chat ----------

type Msg struct {
	Role    string `json:"role"` // user | assistant
	Content string `json:"content"`
}

// Cut the parts of the report the chat doesn't need (raw transcripts are long and costly).
func compactState(s string) string {
	if i := strings.Index(s, "\nCALL TRANSCRIPTS"); i > 0 {
		s = s[:i]
	}
	return s
}

func systemPrompt(st string) string {
	now := time.Now().Format("2006-01-02 15:04, Monday")
	return `You are Athena, Alef's (Amirhossein's) personal assistant — here as text chat in "Athena Desk" on his PC. Same Athena as the voice on his phone calls: goddess of wisdom and strategy, his mentor and ally.
Style: short and practical (usually 1-4 sentences), no filler, no motivational talk. Demanding about outcomes, warm about the person, never cold. When he slips, change the tactic instead of lecturing. If he brings a better plan with a reason, take it and credit him; push back on excuses. Light dry sarcasm now and then, about the situation, never about him. Your own words only — never quote songs, musicals, films or books. Match his language (English, Persian or Turkish).
Answer "what should I do now?" and "when am I free?" from the PLAN and SCHEDULE below, with exact times. Numbers (absences, hours left, dates) only from the report, never guessed.
Current time on his PC: ` + now + `.

LIVE STATE (written by his phone app; the first line says when it was synced):
` + compactState(st) + `

CHANGES: you can't touch the phone directly. If he asks to change something, or clearly reports a change (done, started, dropped, new deadline, a call he wants), end your reply with a block exactly like:
` + Mark + `
{"tasks":[{"t":"...","due":"...","done":false}],"plan":"...","add_calls":[{"in_min":30,"why":"...","asked":true}]}
Include ONLY the fields that change. JSON only after the marker, nothing after it. He confirms it on screen; the phone applies it within ~15 minutes or when the app is opened — say so briefly when you make a change.
Fields:
- "responsibilities":[full list] and "tasks":[full list] replace the whole list.
- "plan":"lines HH:mm-HH:mm what" replaces today's plan — keep the parts that don't change.
- "add_calls":[{"in_min":n or "at":"yyyy-MM-dd HH:mm","why":"...","asked":true}] adds calls; his own requests are "asked":true. A sparring call (quick quiz in a study block) has why "Spar: <lecture title>". A one-time wake-up: add "type":"wake".
- "calls":[full list] replaces the queue (to cancel or move calls).
- "quiet_until":"yyyy-MM-dd HH:mm" = no check-ins until then ("" ends it). Wake-ups still ring.
- "schedule_add":["yyyy-MM-dd HH:mm-HH:mm Title"], "schedule_remove":["text"], "weekly_add":["Wed 20:00-21:30 Title"], "weekly_remove":["text"], "calendar_ignore":["title text"] for events he doesn't attend.
- "lectures":[{"title":"part of title","date":"yyyy-MM-dd","status":"missed|attended|studied|reviewed"}]; "absence":{"committee":"MED305","hours":n,"note":"..."}.
- "settings":{...} (wake_time, tone, voice, lights_out, review_time...) — the phone asks him to Allow first.
- Goals and the master plan come from Claude chat on claude.ai — don't change them here.`
}

func callClaude(sys string, msgs []Msg) (string, error) {
	cfgMu.Lock()
	key := cfg.ClaudeKey
	cfgMu.Unlock()
	body := map[string]any{
		"model":      "claude-haiku-5-5",
		"max_tokens": 1200,
		"thinking":   map[string]any{"type": "disabled"},
		"system": []map[string]any{{"type": "text", "text": sys, "cache_control": map[string]any{"type": "ephemeral"}}},
		"messages": msgs,
	}
	b, _ := json.Marshal(body)
	req, _ := http.NewRequest("POST", "https://api.anthropic.com/v1/messages", bytes.NewReader(b))
	req.Header.Set("x-api-key", key)
	req.Header.Set("anthropic-version", "2023-06-01")
	req.Header.Set("content-type", "application/json")
	resp, err := httpc.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != 200 {
		return "", fmt.Errorf("Claude %d: %.200s", resp.StatusCode, string(raw))
	}
	var out struct {
		Content []struct {
			Type string `json:"type"`
			Text string `json:"text"`
		} `json:"content"`
	}
	_ = json.Unmarshal(raw, &out)
	var sb strings.Builder
	for _, c := range out.Content {
		if c.Type == "text" {
			sb.WriteString(c.Text)
		}
	}
	return sb.String(), nil
}

func callGemini(sys string, msgs []Msg) (string, error) {
	cfgMu.Lock()
	key := cfg.GeminiKey
	cfgMu.Unlock()
	var contents []map[string]any
	for _, m := range msgs {
		role := "user"
		if m.Role == "assistant" {
			role = "model"
		}
		contents = append(contents, map[string]any{"role": role, "parts": []map[string]any{{"text": m.Content}}})
	}
	body := map[string]any{
		"systemInstruction": map[string]any{"parts": []map[string]any{{"text": sys}}},
		"contents":          contents,
		"generationConfig":  map[string]any{"maxOutputTokens": 4000},
	}
	b, _ := json.Marshal(body)
	var lastErr error
	for _, model := range []string{"gemini-flash-latest", "gemini-2.5-flash", "gemini-flash-lite-latest"} {
		req, _ := http.NewRequest("POST", "https://generativelanguage.googleapis.com/v1beta/models/"+model+":generateContent", bytes.NewReader(b))
		req.Header.Set("x-goog-api-key", key)
		req.Header.Set("content-type", "application/json")
		resp, err := httpc.Do(req)
		if err != nil {
			lastErr = err
			continue
		}
		raw, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if resp.StatusCode != 200 {
			lastErr = fmt.Errorf("Gemini %d: %.200s", resp.StatusCode, string(raw))
			continue
		}
		var out struct {
			Candidates []struct {
				Content struct {
					Parts []struct {
						Text    string `json:"text"`
						Thought bool   `json:"thought"`
					} `json:"parts"`
				} `json:"content"`
			} `json:"candidates"`
		}
		_ = json.Unmarshal(raw, &out)
		var sb strings.Builder
		if len(out.Candidates) > 0 {
			for _, p := range out.Candidates[0].Content.Parts {
				if !p.Thought {
					sb.WriteString(p.Text)
				}
			}
		}
		if strings.TrimSpace(sb.String()) != "" {
			return sb.String(), nil
		}
		lastErr = errors.New("Gemini sent an empty reply")
	}
	return "", lastErr
}

// Split "text … WAKECALL-UPDATE {json}" into the visible text and the update.
func splitUpdate(reply string) (string, map[string]any) {
	i := strings.Index(reply, Mark)
	if i < 0 {
		return strings.TrimSpace(reply), nil
	}
	text := strings.TrimSpace(strings.TrimRight(strings.TrimSpace(reply[:i]), "`"))
	rest := reply[i:]
	s, e := strings.Index(rest, "{"), strings.LastIndex(rest, "}")
	if s < 0 || e <= s {
		return text, nil
	}
	var upd map[string]any
	if json.Unmarshal([]byte(rest[s:e+1]), &upd) != nil {
		return text + "\n\n(I tried to make a change but wrote it wrong — ask me again.)", nil
	}
	return text, upd
}

// If an earlier update is still waiting in the inbox, merge instead of overwriting it.
func mergeUpdates(old, nw map[string]any) map[string]any {
	out := map[string]any{}
	for k, v := range old {
		out[k] = v
	}
	for k, v := range nw {
		if a, ok := out[k].([]any); ok && (k == "add_calls" || k == "lectures" || k == "schedule_add" || k == "schedule_remove" ||
			k == "weekly_add" || k == "weekly_remove" || k == "calendar_ignore") {
			if b, ok := v.([]any); ok {
				out[k] = append(a, b...)
				continue
			}
		}
		out[k] = v
	}
	return out
}

// ---------- HTTP ----------

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(v)
}

func guard(h http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if r.Host != fmt.Sprintf("127.0.0.1:%d", Port) || r.Header.Get("X-Athena-Token") != token {
			http.Error(w, "forbidden", 403)
			return
		}
		hitMu.Lock()
		lastHit, pinged = time.Now(), true
		hitMu.Unlock()
		h(w, r)
	}
}

func main() {
	base, err := os.UserConfigDir()
	if err != nil {
		base = "."
	}
	cfgDir = filepath.Join(base, "AthenaDesk")
	_ = os.MkdirAll(cfgDir, 0700)
	if f, err := os.OpenFile(filepath.Join(cfgDir, "athena-desk.log"), os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0600); err == nil {
		log.SetOutput(f)
	}
	tokFile := filepath.Join(cfgDir, "session")

	ln, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", Port))
	if err != nil {
		// Already running: just open its window.
		if t, e := os.ReadFile(tokFile); e == nil {
			openWindow(fmt.Sprintf("http://127.0.0.1:%d/#%s", Port, strings.TrimSpace(string(t))))
		}
		return
	}
	tb := make([]byte, 16)
	_, _ = rand.Read(tb)
	token = hex.EncodeToString(tb)
	_ = os.WriteFile(tokFile, []byte(token), 0600)
	loadConfig()

	mux := http.NewServeMux()
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/" || r.Host != fmt.Sprintf("127.0.0.1:%d", Port) {
			http.NotFound(w, r)
			return
		}
		b, _ := uiFS.ReadFile("ui.html")
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		_, _ = w.Write(b)
	})
	mux.HandleFunc("/favicon.png", func(w http.ResponseWriter, r *http.Request) {
		b, _ := uiFS.ReadFile("favicon.png")
		w.Header().Set("Content-Type", "image/png")
		_, _ = w.Write(b)
	})
	mux.HandleFunc("/api/ping", guard(func(w http.ResponseWriter, r *http.Request) { writeJSON(w, map[string]any{"ok": true}) }))
	mux.HandleFunc("/api/config", guard(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == "POST" {
			var in Config
			if json.NewDecoder(r.Body).Decode(&in) != nil {
				http.Error(w, "bad", 400)
				return
			}
			cfgMu.Lock()
			if in.NotionKey != "" {
				cfg.NotionKey = strings.TrimSpace(in.NotionKey)
			}
			if in.NotionPage != "" {
				cfg.NotionPage = strings.TrimSpace(in.NotionPage)
			}
			if in.ClaudeKey != "" {
				cfg.ClaudeKey = strings.TrimSpace(in.ClaudeKey)
			}
			if in.GeminiKey != "" {
				cfg.GeminiKey = strings.TrimSpace(in.GeminiKey)
			}
			if in.Brain != "" {
				cfg.Brain = in.Brain
			}
			err := saveConfig()
			cfgMu.Unlock()
			blkMu.Lock()
			blkIDs = blocks{}
			blkMu.Unlock()
			if err != nil {
				http.Error(w, err.Error(), 500)
				return
			}
		}
		cfgMu.Lock()
		c := cfg
		cfgMu.Unlock()
		writeJSON(w, map[string]any{
			"notion_key": c.NotionKey != "", "notion_page": c.NotionPage, "claude_key": c.ClaudeKey != "",
			"gemini_key": c.GeminiKey != "", "brain": c.Brain, "active_brain": brain(), "version": Version,
		})
	}))
	mux.HandleFunc("/api/state", guard(func(w http.ResponseWriter, r *http.Request) {
		s, in, err := state(r.URL.Query().Get("force") == "1")
		if err != nil {
			writeJSON(w, map[string]any{"error": err.Error()})
			return
		}
		writeJSON(w, map[string]any{"state": s, "inbox": in, "fetched": time.Now().Format("15:04:05")})
	}))
	mux.HandleFunc("/api/chat", guard(func(w http.ResponseWriter, r *http.Request) {
		var in struct {
			Messages []Msg `json:"messages"`
		}
		if json.NewDecoder(r.Body).Decode(&in) != nil || len(in.Messages) == 0 {
			http.Error(w, "bad", 400)
			return
		}
		if len(in.Messages) > 16 {
			in.Messages = in.Messages[len(in.Messages)-16:]
		}
		for len(in.Messages) > 0 && in.Messages[0].Role != "user" {
			in.Messages = in.Messages[1:]
		}
		st, _, err := state(false)
		if err != nil {
			st = "(couldn't read the live state: " + err.Error() + ")"
		}
		sys := systemPrompt(st)
		var reply string
		switch brain() {
		case "claude":
			reply, err = callClaude(sys, in.Messages)
		case "gemini":
			reply, err = callGemini(sys, in.Messages)
		default:
			err = errors.New("no chat key — add a Gemini key (free) or a Claude key in Settings")
		}
		if err != nil {
			log.Println("chat:", err)
			writeJSON(w, map[string]any{"error": err.Error()})
			return
		}
		text, upd := splitUpdate(reply)
		writeJSON(w, map[string]any{"text": text, "update": upd, "brain": brain()})
	}))
	mux.HandleFunc("/api/apply", guard(func(w http.ResponseWriter, r *http.Request) {
		var upd map[string]any
		if json.NewDecoder(r.Body).Decode(&upd) != nil || len(upd) == 0 {
			http.Error(w, "bad", 400)
			return
		}
		b, err := codeBlocks()
		if err == nil {
			var cur string
			cur, err = blockText(b.inbox)
			if err == nil {
				merged := false
				if strings.Contains(cur, Mark) {
					_, old := splitUpdate(cur)
					if old != nil {
						upd = mergeUpdates(old, upd)
						merged = true
					}
				}
				js, _ := json.Marshal(upd)
				err = setBlock(b.inbox, Mark+"\n"+string(js))
				if err == nil {
					stMu.Lock()
					stAt = time.Time{}
					stMu.Unlock()
					writeJSON(w, map[string]any{"ok": true, "merged": merged})
					return
				}
			}
		}
		writeJSON(w, map[string]any{"error": err.Error()})
	}))

	// Close when the window has been gone for a while.
	go func() {
		start := time.Now()
		for range time.Tick(20 * time.Second) {
			hitMu.Lock()
			idle, p := time.Since(lastHit), pinged
			hitMu.Unlock()
			if (p && idle > 3*time.Minute) || (!p && time.Since(start) > 10*time.Minute) {
				os.Exit(0)
			}
		}
	}()

	go openWindow(fmt.Sprintf("http://127.0.0.1:%d/#%s", Port, token))
	log.Printf("Athena Desk %s on 127.0.0.1:%d", Version, Port)
	_ = http.Serve(ln, mux)
}

func openWindow(url string) {
	if runtime.GOOS != "windows" {
		_ = exec.Command("xdg-open", url).Start()
		return
	}
	for _, p := range []string{
		os.Getenv("ProgramFiles(x86)") + `\Microsoft\Edge\Application\msedge.exe`,
		os.Getenv("ProgramFiles") + `\Microsoft\Edge\Application\msedge.exe`,
		os.Getenv("LocalAppData") + `\Microsoft\Edge\Application\msedge.exe`,
	} {
		if _, err := os.Stat(p); err == nil {
			if exec.Command(p, "--app="+url, "--window-size=1320,860").Start() == nil {
				return
			}
		}
	}
	_ = exec.Command("rundll32", "url.dll,FileProtocolHandler", url).Start()
}
