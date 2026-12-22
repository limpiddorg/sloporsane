#include "subsession_report.hpp"
#include "session_history_view.hpp"
#include <algorithm>

namespace {
using Json = nlohmann::json;
using Statement = SessionDatabase::Statement;
constexpr std::size_t MAX_DETAIL_BYTES = 512;

std::string oneLine(std::string text) {
    if (text.size() > MAX_DETAIL_BYTES) {
        auto end = MAX_DETAIL_BYTES - 3;
        while ((static_cast<unsigned char>(text[end]) & 0xc0) == 0x80) --end;
        text.resize(end);
        text += "...";
    }
    for (char& c : text) if (static_cast<unsigned char>(c) < ' ') c = ' ';
    return text;
}

std::string detail(const std::string& name, const Json& args, const std::filesystem::path& workspace) {
    const auto relative = [&](const std::string& file) {
        auto path = std::filesystem::path(file).lexically_normal();
        if (path.is_absolute()) path = path.lexically_proximate(workspace);
        return path.generic_string();
    };
    std::string label;
    if (name == "read") {
        if (auto file = args.find("filePath"); file != args.end() && file->is_string()) label = relative(*file);
    } else if (name == "skill") {
        if (auto skill = args.find("name"); skill != args.end() && skill->is_string()) label = *skill;
    } else {
        const auto brief = SessionHistoryView::fileArguments(name, args);
        if (brief.contains("pattern")) label = brief.at("pattern");
        if (brief.contains("mainCommand")) label = brief.at("mainCommand");
        if (brief.contains("filePath") && !brief.contains("filePaths")) label = relative(brief.at("filePath"));
        if (brief.contains("filePaths")) for (const auto& file : brief.at("filePaths")) {
            if (!label.empty()) label += ", ";
            label += relative(file);
            if (label.size() > MAX_DETAIL_BYTES) break;
        }
    }
    return oneLine(label.empty() ? name : name + " " + label);
}
}

void SubsessionReport::append(const Message& message) {
    if (message.compaction) {
        startActivity = true;
        return;
    }
    if (message.role != MessageRole::ASSISTANT && message.role != MessageRole::TOOL) return;
    bool firstText = true;
    for (const auto& part : message.content) {
        if (const auto* text = std::get_if<TextContent>(&part)) {
            if (message.role != MessageRole::ASSISTANT || text->text.find_first_not_of(" \r\n\t") == std::string::npos) continue;
            if (blocks.empty() || (firstText && !blocks.back().text.empty())) blocks.emplace_back();
            blocks.back().text += text->text;
            firstText = false;
            startActivity = true;
            if (message.metadata) hasAnswer = true;
        } else if (const auto* call = std::get_if<ToolCallContent>(&part)) {
            if (startActivity) blocks.emplace_back();
            startActivity = false;
            auto& calls = blocks.back().calls;
            pending.emplace(call->callId, std::pair{blocks.size() - 1, calls.size()});
            calls.push_back({oneLine(call->toolName), detail(call->toolName, call->arguments, workspace)});
        } else if (const auto* result = std::get_if<ToolResultContent>(&part)) {
            const auto [found, end] = pending.equal_range(result->callId);
            if (found == end) continue;
            const auto [block, index] = found->second;
            pending.erase(found);
            auto& call = blocks[block].calls[index];
            const auto& meta = result->metadata;
            if (meta.contains("approved_action")) {
                const auto& replay = meta.at("approved_action");
                call.name = oneLine(replay.at("tool"));
                call.detail = detail(call.name, replay.at("arguments"), workspace);
            }
            if (meta.value("permission_denied", false)) call.detail += " [refused]";
            else if (result->isError || meta.value("timedOut", false) || (meta.contains("exit") && meta.at("exit") != 0))
                call.detail += " [failed]";
        }
    }
}

std::string SubsessionReport::publish(SessionDatabase& db, const std::string& child, const std::string& turn) const {
    if (!hasAnswer) return {};
    // Include undone turns in ID allocation, but never in reads. An ID already
    // seen by the parent must not be reassigned to a different activity.
    Statement count(db, "SELECT COUNT(*) FROM subsession_activities WHERE child=?");
    count.bind(1, child); count.step();
    auto number = count.integer(0);
    std::string report;
    for (const auto& block : blocks) {
        if (!report.empty()) report += "\n\n";
        if (!block.calls.empty()) {
            const auto id = "activity_" + std::to_string(++number);
            std::vector<std::pair<std::string, std::size_t>> counts;
            std::vector<std::string> lines;
            for (const auto& call : block.calls) {
                lines.push_back(call.detail);
                auto found = std::ranges::find_if(counts, [&](const auto& entry) { return entry.first == call.name; });
                if (found == counts.end()) counts.emplace_back(call.name, 1);
                else ++found->second;
            }
            report += "[activity_id: " + id + "] ";
            for (const auto& [name, total] : counts) {
                if (name != counts.front().first) report += ", ";
                report += std::to_string(total) + " " + name;
                if (total > 1 && (name == "read" || name == "write" || name == "edit" || name == "glob" || name == "grep"))
                    report += 's';
            }
            if (!block.text.empty()) report += '\n';
            Statement save(db, "INSERT INTO subsession_activities(child,id,turn,calls) VALUES(?,?,?,?)");
            save.bind(1, child); save.bind(2, id); save.bind(3, turn); save.bind(4, Json(lines).dump()); save.step();
        }
        report += block.text;
    }
    // The final generation is already journaled. Its prose is the projection
    // for the whole turn; the individual bodies stay untouched for Read.
    Statement saveReply(db, "UPDATE subsession_messages SET prose=? WHERE seq=(SELECT MAX(seq) "
        "FROM subsession_messages WHERE child=? AND turn=? AND role='assistant')");
    saveReply.bind(1, report); saveReply.bind(2, child); saveReply.bind(3, turn); saveReply.step();
    return report;
}
