#ifndef SOS_LEGACY_FLOW_FIXTURE_HPP
#define SOS_LEGACY_FLOW_FIXTURE_HPP

#include <daemon/session/session_database.hpp>
#include <nlohmann/json.hpp>

// Turn a single, unpruned test flow into the pre-SQLite fixture that the test
// can then downgrade or edit before restarting, without a production exporter.
inline nlohmann::json legacyFlowFixture(const std::filesystem::path& directory) {
    using nlohmann::json;
    const auto path = directory / "flows.sqlite";
    json result = {{"schema", 7}, {"records", json::array()}};
    {
        SessionDatabase db(path, true);
        SessionDatabase::Statement meta(db, "SELECT sequence,workspace FROM metadata,flows");
        if (!meta.step()) throw std::logic_error("Missing test flow");
        result["sequence"] = meta.integer(0);
        auto& record = result["records"].emplace_back(json{{"workspace", meta.text(1)}, {"pending", json::array()}});
        if (meta.step()) throw std::logic_error("Expected a single flow");
        auto read = [&](const char* sql) {
            auto values = json::array();
            SessionDatabase::Statement rows(db, sql);
            while (rows.step()) values.push_back(json::parse(rows.text(0)));
            return values;
        };
        record["revisions"] = read("SELECT data FROM revisions ORDER BY version");
        record["tasks"] = read("SELECT data FROM tasks ORDER BY ordinal");
        record["runs"] = read("SELECT data FROM jobs ORDER BY slot");
        for (auto& run : record["runs"]) {
            if (run.contains("switchJob")) {
                result["schema"] = 9;
                result["retiredSessions"] = json::array();
                run["switchJob"] = run.at("switchJob").get<std::size_t>() - 1;
            }
            for (auto& index : run.at("parents")) index = index.get<std::size_t>() - 1;
        }
        SessionDatabase::Statement queue(db, "SELECT receiver,slot,arrived FROM deliveries ORDER BY rowid");
        while (queue.step()) record["pending"].push_back({{"receiver", queue.text(0)}, {"run", queue.integer(1) - 1},
            {"arrivedMs", queue.integer(2)}});
    }
    std::filesystem::remove(path);
    return result;
}

#endif // SOS_LEGACY_FLOW_FIXTURE_HPP
