// log_excerpt.h -- the part of a run or install log that goes into a problem report.
//
// "Report a problem" opens a GitHub form through its URL, which holds a few thousand characters at most, and most
// people never drag the log file in. So the form gets the lines that say what failed, picked from the log:
//
//   1. The failure itself: the first "FATAL EXCEPTION" (the Java exception and its "Caused by"s), "[win.apk] crash:"
//      (a native crash and its stack), "Fatal signal" / "Abort message", or "INSTALL_FAILED"; from that line to the
//      first blank line, 80 lines at most. In a stack trace the first frames of each exception are kept first.
//   2. The lines that say how it ended: the crash dump's name, exitProcess, "[E] launcher:".
//   3. The log's last lines, the newest first.
//   4. With no failure line in the log: its last "[E]" lines and its last lines.
//
// Lines go in by that priority until the budget, counted as the URL-escaped size, is spent; they come out in the
// log's order, with "..." where lines were left out. Every line is made anonymous first: the Windows user's folder
// (C:\Users\<name>\) becomes %USERNAME%, and e-mail addresses and phone numbers are replaced.
//
// No Windows call here, so test/log_excerpt_test.cpp builds it with any compiler.

#pragma once

#include <algorithm>
#include <cctype>
#include <cstddef>
#include <regex>
#include <string>
#include <vector>

namespace winapk::launcher::log_excerpt {

// The size of `s` in a URL query value: unreserved characters stay, everything else is %XX per UTF-8 byte.
inline size_t escaped_size(const std::string& s) {
    size_t n = 0;
    for (const unsigned char c : s) {
        n += (std::isalnum(c) || c == '-' || c == '_' || c == '.' || c == '~') ? 1 : 3;
    }
    return n;
}

inline bool contains(const std::string& s, const char* what) { return s.find(what) != std::string::npos; }

inline bool equals_ignore_case(const std::string& a, size_t pos, const std::string& b) {
    if (pos + b.size() > a.size()) return false;
    for (size_t i = 0; i < b.size(); ++i) {
        if (std::tolower(static_cast<unsigned char>(a[pos + i])) != std::tolower(static_cast<unsigned char>(b[i]))) {
            return false;
        }
    }
    return true;
}

// One line with the user's details taken out. `user` is the Windows user name (USERNAME), which can also appear
// outside a path (a "Users\<name>" folder that was renamed, a log line that names the account).
inline std::string anonymize(std::string line, const std::string& user) {
    // Any profile folder: C:\Users\<name>\ and the forward-slash spelling; the shared folders keep their names.
    static const std::regex profile(R"(([A-Za-z]:[\\/]+Users[\\/]+)([^\\/:*?"<>|\r\n]+))", std::regex::icase);
    std::string out;
    auto begin = std::sregex_iterator(line.begin(), line.end(), profile);
    size_t last = 0;
    for (auto it = begin; it != std::sregex_iterator(); ++it) {
        const std::smatch& m = *it;
        const std::string name = m[2].str();
        out.append(line, last, static_cast<size_t>(m.position(0)) - last);
        out += m[1].str();
        std::string lower = name;
        std::transform(lower.begin(), lower.end(), lower.begin(), [](unsigned char c) { return std::tolower(c); });
        out += (lower == "public" || lower == "default" || lower == "all users") ? name : std::string("%USERNAME%");
        last = static_cast<size_t>(m.position(0) + m.length(0));
    }
    out.append(line, last, std::string::npos);
    line = std::move(out);

    // The bare user name, where it stands as a word of its own.
    if (user.size() >= 3) {
        auto word = [](unsigned char c) { return std::isalnum(c) || c == '_' || c >= 0x80; };
        for (size_t pos = 0; pos + user.size() <= line.size();) {
            if (equals_ignore_case(line, pos, user) &&
                (pos == 0 || !word(static_cast<unsigned char>(line[pos - 1]))) &&
                (pos + user.size() == line.size() || !word(static_cast<unsigned char>(line[pos + user.size()])))) {
                line.replace(pos, user.size(), "%USERNAME%");
                pos += 10;
            } else {
                ++pos;
            }
        }
    }

    static const std::regex email(R"([A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,})");
    line = std::regex_replace(line, email, "<email>");
    // Phone numbers: Israeli mobiles (05X-XXX-XXXX, +972-5X...) and international numbers written with a "+".
    static const std::regex phone(
        R"((^|[^0-9A-Za-z+])((\+972[- ]?|0)5[0-9][- ]?[0-9]{3}[- ]?[0-9]{4}|\+[1-9][0-9]{0,2}[- ]?[0-9][0-9 -]{6,14}[0-9])(?![0-9]))");
    line = std::regex_replace(line, phone, "$1<phone>");
    return line;
}

struct Picked {
    size_t index;   // line number in the log
    int priority;   // lower goes in first
};

// The excerpt of `log` (the log file's text, UTF-8) whose URL-escaped size is at most `budget`. Empty when the log
// is empty.
inline std::string excerpt(const std::string& log, const std::string& user, size_t budget = 4500) {
    constexpr size_t kMaxLine = 300;     // a longer line is cut; a translator command line runs to 400 characters
    constexpr size_t kMaxBlock = 80;     // lines of the failure block
    constexpr size_t kFirstFrames = 8;   // frames of each exception that go in with the block's text
    constexpr size_t kTail = 25;         // last lines of the log
    constexpr size_t kErrors = 10;       // "[E]" lines when no failure line is found

    std::vector<std::string> lines;
    for (size_t start = 0; start < log.size();) {
        size_t end = log.find('\n', start);
        if (end == std::string::npos) end = log.size();
        std::string line = log.substr(start, end - start);
        if (!line.empty() && line.back() == '\r') line.pop_back();
        lines.push_back(std::move(line));
        start = end + 1;
    }
    while (!lines.empty() && lines.back().find_first_not_of(" \t") == std::string::npos) lines.pop_back();
    if (lines.empty()) return {};

    // A line's text after the runtime's "   3.725 " time stamp, if it has one.
    auto text = [&](size_t i) -> std::string {
        const std::string& l = lines[i];
        size_t p = l.find_first_not_of(' ');
        if (p == std::string::npos) return {};
        size_t q = p;
        while (q < l.size() && (std::isdigit(static_cast<unsigned char>(l[q])) || l[q] == '.')) ++q;
        if (q > p && q < l.size() && l[q] == ' ' && contains(l.substr(p, q - p), ".")) return l.substr(q + 1);
        return l.substr(p);
    };
    auto blank = [&](size_t i) { return text(i).find_first_not_of(" \t") == std::string::npos; };
    auto frame = [&](size_t i) {
        const std::string t = text(i);
        const size_t p = t.find_first_not_of(" \t");
        return p != std::string::npos && (t.compare(p, 3, "at ") == 0 || t.compare(p, 4, "... ") == 0 ||
                                          contains(t, "  stack[") || contains(t, "  #"));
    };

    std::vector<Picked> picked;
    auto pick = [&](size_t i, int priority) { picked.push_back({i, priority}); };

    size_t anchor = lines.size();
    for (size_t i = 0; i < lines.size() && anchor == lines.size(); ++i) {
        const std::string& l = lines[i];
        if (contains(l, "FATAL EXCEPTION") || contains(l, "[win.apk] crash:") || contains(l, "Fatal signal") ||
            contains(l, "Abort message") || contains(l, "INSTALL_FAILED") || contains(l, "Exception in thread \"main\"")) {
            anchor = i;
        }
    }
    if (anchor < lines.size()) {
        size_t frames = 0;
        for (size_t i = anchor; i < lines.size() && i < anchor + kMaxBlock; ++i) {
            if (i > anchor && blank(i)) break;
            if (frame(i)) {
                // The first frames of each exception, then the rest after everything else of note.
                pick(i, frames++ < kFirstFrames ? 1 : 4);
            } else {
                frames = 0;  // "Caused by:" starts the next exception's frames
                pick(i, 0);
            }
        }
    } else {
        size_t errors = 0;
        for (size_t i = lines.size(); i-- > 0 && errors < kErrors;) {
            if (contains(text(i), "[E] ")) {
                pick(i, 2);
                ++errors;
            }
        }
    }
    for (size_t i = 0; i < lines.size(); ++i) {
        const std::string& l = lines[i];
        if ((i > anchor || anchor == lines.size()) &&
            (contains(l, "crash dump:") || contains(l, "exitProcess(") || contains(l, "[E] launcher:"))) {
            pick(i, 1);
        }
    }
    // The tail, newest first: priority 3 for the last line, rising by one every five lines up.
    for (size_t k = 0; k < kTail && k < lines.size(); ++k) pick(lines.size() - 1 - k, 3 + static_cast<int>(k / 5));

    std::stable_sort(picked.begin(), picked.end(), [](const Picked& a, const Picked& b) { return a.priority < b.priority; });

    std::vector<std::string> shown(lines.size());
    std::vector<bool> in(lines.size(), false);
    size_t used = 0;
    for (const Picked& p : picked) {
        if (in[p.index]) continue;
        std::string line = anonymize(lines[p.index], user);
        if (line.size() > kMaxLine) {
            size_t cut = kMaxLine;
            while (cut > 0 && (static_cast<unsigned char>(line[cut]) & 0xC0) == 0x80) --cut;  // not mid-character
            line = line.substr(0, cut) + "...";
        }
        const size_t cost = escaped_size(line) + 3 + 12;  // the newline, and room for a "..." line before it
        if (used + cost > budget) continue;               // a shorter line further down may still fit
        used += cost;
        in[p.index] = true;
        shown[p.index] = std::move(line);
    }

    std::string out;
    bool gap = false;
    for (size_t i = 0; i < lines.size(); ++i) {
        if (!in[i]) {
            gap = true;
            continue;
        }
        if (gap && !out.empty()) out += "...\n";
        gap = false;
        out += shown[i];
        out += '\n';
    }
    if (gap && !out.empty()) out += "...\n";
    return out;
}

}  // namespace winapk::launcher::log_excerpt
