#include <iostream>
#include <string>
#include <vector>
#include <filesystem>
#include <fstream>
#include <map>
#include <set>
#include <regex>
#include <sstream>
#include <iomanip>
#include <iterator>
#include <utility>
#include <algorithm>
#include <cctype>

#define XXH_INLINE_ALL
#include <xxhash.h>

#include "mkapk_helpers.hpp"
#include "mkapk_tools.hpp"
#include "mkapk_config.hpp"
#include "mkapk_plugin_manager.hpp"

namespace fs = std::filesystem;

/**
 * SECTION 1: HASHING ENGINE (XXH3 64-bit streaming)
 */
std::string get_file_hash(const fs::path& file_path) {
    if (!fs::exists(file_path)) {
        return "";
    }

    std::ifstream file(file_path, std::ios::binary);
    if (!file.is_open()) return "";

    XXH3_state_t* state = XXH3_createState();
    if (state == nullptr) return "";

    if (XXH3_64bits_reset(state) == XXH_ERROR) {
        XXH3_freeState(state);
        return "";
    }

    char buffer[4096];
    while (file.read(buffer, sizeof(buffer)) || file.gcount()) {
        if (XXH3_64bits_update(state, buffer, file.gcount()) == XXH_ERROR) {
            XXH3_freeState(state);
            return "";
        }
    }

    XXH64_hash_t hash = XXH3_64bits_digest(state);
    XXH3_freeState(state);

    std::stringstream stream;
    stream << std::setfill('0') << std::setw(16) << std::hex << hash;
    return stream.str();
}

/**
 * Computes a deterministic XXH3 64-bit hash of an entire directory:
 * 1. Collects all regular files recursively.
 * 2. Sorts lexicographically by relative generic paths to guarantee repeatability across OS platforms.
 * 3. Streams each relative path and file content hash into XXH3_64bits_update.
 */
std::string get_dir_hash(const fs::path& dir_path) {
    if (!fs::exists(dir_path) || !fs::is_directory(dir_path)) {
        return "";
    }

    std::vector<std::pair<std::string, fs::path>> file_entries;
    for (const auto& entry : fs::recursive_directory_iterator(dir_path)) {
        if (entry.is_regular_file()) {
            file_entries.emplace_back(fs::relative(entry.path(), dir_path).generic_string(), entry.path());
        }
    }

    std::sort(file_entries.begin(), file_entries.end(), [](const auto& a, const auto& b) {
        return a.first < b.first;
    });

    XXH3_state_t* state = XXH3_createState();
    if (!state) return "";
    XXH3_64bits_reset(state);

    std::vector<char> buffer(65536); // 64KB buffer for optimal I/O throughput
    for (const auto& [rel_path, abs_path] : file_entries) {
        XXH3_64bits_update(state, rel_path.data(), rel_path.size());

        std::ifstream file(abs_path, std::ios::binary);
        while (file.read(buffer.data(), buffer.size()) || file.gcount()) {
            XXH3_64bits_update(state, buffer.data(), file.gcount());
        }
    }

    XXH64_hash_t hash = XXH3_64bits_digest(state);
    XXH3_freeState(state);

    std::stringstream stream;
    stream << std::setfill('0') << std::setw(16) << std::hex << hash;
    return stream.str();
}

/**
 * INTERNAL HELPERS
 */
static fs::path get_profile_state_path(const fs::path& build_dir, bool is_release) {
    fs::path hash_dir = build_dir / ".hashes";
    fs::create_directories(hash_dir);
    return is_release ? (hash_dir / "release_file_hashes.txt") : (hash_dir / "debug_file_hashes.txt");
}

static std::map<std::string, std::map<std::string, std::string>> load_state_map(const fs::path& hash_file) {
    std::map<std::string, std::map<std::string, std::string>> state;
    if (!fs::exists(hash_file)) return state;

    std::ifstream f(hash_file);
    std::string line;
    while (std::getline(f, line)) {
        if (line.empty()) continue;
        std::stringstream ss(line);
        std::string type, path, hash;
        if (std::getline(ss, type, '|') && std::getline(ss, path, '|') && std::getline(ss, hash, '|')) {
            state[type][path] = hash;
        }
    }
    return state;
}

/**
 * SECTION 2: CROSS-LANGUAGE JVM DEPENDENCY RESOLUTION
 * If a .java or .kt file changes, finds all other .java and .kt files that refer to its symbols
 * (including Kotlin's generated *Kt top-level façade class for Java callers).
 */
static std::vector<fs::path> expand_jvm_dependencies(
    const fs::path& src_path,
    const std::vector<fs::path>& directly_changed_jvm)
{
    if (directly_changed_jvm.empty() || !fs::exists(src_path)) {
        return directly_changed_jvm;
    }

    auto add_symbols = [](const fs::path& file, std::set<std::string>& symbols) {
        std::string stem = file.stem().string();
        if (!stem.empty()) {
            symbols.insert(stem);
            if (file.extension() == ".kt") {
                symbols.insert(stem + "Kt");
            }
        }
    };

    std::set<std::string> changed_class_symbols;
    for (const auto& file : directly_changed_jvm) {
        add_symbols(file, changed_class_symbols);
    }

    std::set<fs::path> resolved_batch(directly_changed_jvm.begin(), directly_changed_jvm.end());
    std::vector<std::pair<fs::path, std::string>> source_cache;

    // Cache content of all other Java and Kotlin sources in memory for quick scanning
    for (const auto& entry : fs::recursive_directory_iterator(src_path)) {
        if (!entry.is_regular_file()) continue;
        std::string ext = entry.path().extension().string();
        if (ext == ".java" || ext == ".kt") {
            if (resolved_batch.find(entry.path()) == resolved_batch.end()) {
                std::ifstream f(entry.path());
                std::string content((std::istreambuf_iterator<char>(f)), std::istreambuf_iterator<char>());
                source_cache.push_back({entry.path(), content});
            }
        }
    }

    // Fixed-point traversal: propagate dependencies transitively across Java and Kotlin
    bool discovered_new = true;
    while (discovered_new) {
        discovered_new = false;
        for (auto it = source_cache.begin(); it != source_cache.end();) {
            bool depends = false;
            auto is_ident_char = [](unsigned char c) {
                return std::isalnum(c) || c == '_' || c == '$';
            };
            for (const auto& sym : changed_class_symbols) {
                if (sym.empty()) continue;
                size_t pos = it->second.find(sym);
                while (pos != std::string::npos) {
                    bool left_ok = (pos == 0) || !is_ident_char(static_cast<unsigned char>(it->second[pos - 1]));
                    size_t end_pos = pos + sym.size();
                    bool right_ok = (end_pos >= it->second.size()) || !is_ident_char(static_cast<unsigned char>(it->second[end_pos]));
                    if (left_ok && right_ok) {
                        depends = true;
                        break;
                    }
                    pos = it->second.find(sym, pos + 1);
                }
                if (depends) break;
            }

            if (depends) {
                resolved_batch.insert(it->first);
                add_symbols(it->first, changed_class_symbols);
                it = source_cache.erase(it);
                discovered_new = true;
            } else {
                ++it;
            }
        }
    }

    return std::vector<fs::path>(resolved_batch.begin(), resolved_batch.end());
}

/**
 * SECTION 2: CONCRETE CHANGE CHECKER IMPLEMENTATION
 */
class IncrementalChangeChecker : public IChangeChecker {
public:
    std::pair<BuildResults, std::map<std::string, std::string>> detect_changes(
        const fs::path& build_dir,
        const MkapkConfig& config,
        bool force_all,
        bool is_release) override
    {
        fs::path hash_file = get_profile_state_path(build_dir, is_release);
        std::string current_mode = is_release ? "release" : "debug";
        auto old_state = load_state_map(hash_file);

        BuildResults results;
        std::map<std::string, std::string> next_state;

        // 1. Mode Switch Detection
        results.mode_switched = (old_state["meta"]["mode"] != current_mode);
        next_state["meta|mode"] = current_mode;

        // 2. Discover Plugins
        std::map<std::string, LanguagePlugin> installed_plugins = MkapkPluginManager::load_installed_plugins();
        if (installed_plugins.find(".java") == installed_plugins.end()) {
            installed_plugins[".java"] = {"java", "javac", ".java", "jvm", "", true};
        }
        if (installed_plugins.find(".kt") == installed_plugins.end()) {
            installed_plugins[".kt"] = {"kotlin", "kotlinc", ".kt", "jvm", "", true};
        }
        std::vector<std::string> native_exts = {".cpp", ".h", ".c", ".s", ".cc", ".hpp"};
        for (const auto& ext : native_exts) {
            if (installed_plugins.find(ext) == installed_plugins.end()) {
                installed_plugins[ext] = {"native", "clang", ext, "native", "", true};
            }
        }

        results.changed_files["java"] = {};
        results.changed_files["kotlin"] = {};
        results.changed_files["native"] = {};

        // 3. Scan Source Files
        fs::path src_path = MkapkEnv::resolve_path(config.src_dir);
        std::vector<fs::path> directly_changed_java;

        if (fs::exists(src_path)) {
            for (const auto& entry : fs::recursive_directory_iterator(src_path)) {
                if (!entry.is_regular_file()) continue;

                std::string rel_path = fs::relative(entry.path(), src_path).string();
                std::string f_hash = get_file_hash(entry.path());
                next_state["src|" + rel_path] = f_hash;

                if (force_all || results.mode_switched || old_state["src"][rel_path] != f_hash) {
                    std::string ext = entry.path().extension().string();
                    if (ext == ".java") {
                        directly_changed_java.push_back(entry.path());
                    } else {
                        auto plugin_match = installed_plugins.find(ext);
                        if (plugin_match != installed_plugins.end()) {
                            results.changed_files[plugin_match->second.name].push_back(entry.path());
                        }
                    }
                }
            }
        }

        // Expand Java and Kotlin changes transitively across both languages
        std::vector<fs::path> directly_changed_jvm = directly_changed_java;
        auto& kt_changed = results.changed_files["kotlin"];
        directly_changed_jvm.insert(directly_changed_jvm.end(), kt_changed.begin(), kt_changed.end());

        std::vector<fs::path> expanded_jvm = expand_jvm_dependencies(src_path, directly_changed_jvm);
        results.changed_files["java"].clear();
        results.changed_files["kotlin"].clear();
        for (const auto& p : expanded_jvm) {
            std::string ext = p.extension().string();
            if (ext == ".java") {
                results.changed_files["java"].push_back(p);
            } else if (ext == ".kt") {
                results.changed_files["kotlin"].push_back(p);
            }
        }


        // 4. Scan Resources
        fs::path res_path = MkapkEnv::resolve_path(config.res_dir);
        if (fs::exists(res_path)) {
            for (const auto& entry : fs::recursive_directory_iterator(res_path)) {
                if (!entry.is_regular_file()) continue;
                std::string rel_path = fs::relative(entry.path(), res_path).string();
                std::string f_hash = get_file_hash(entry.path());
                next_state["res|" + rel_path] = f_hash;

                if (force_all || results.mode_switched || old_state["res"][rel_path] != f_hash) {
                    results.changed_resources.push_back(entry.path());
                    results.res_changed = true;
                }
            }
        }

        // 5. Scan Assets
        fs::path assets_path = MkapkEnv::resolve_path(config.assets_dir);
        if (fs::exists(assets_path)) {
            for (const auto& entry : fs::recursive_directory_iterator(assets_path)) {
                if (!entry.is_regular_file()) continue;
                std::string rel_path = fs::relative(entry.path(), assets_path).string();
                std::string f_hash = get_file_hash(entry.path());
                next_state["asset|" + rel_path] = f_hash;

                if (force_all || results.mode_switched || old_state["asset"][rel_path] != f_hash) {
                    results.changed_assets.push_back(entry.path());
                    results.assets_changed = true;
                }
            }
        }

        // 6. Source, Resource & Asset Deletions Check
        for (auto const& [old_path, hash] : old_state["src"]) {
            if (next_state.find("src|" + old_path) == next_state.end()) {
                results.deleted_files["src"].push_back(fs::path(old_path));
            }
        }

        for (auto const& [old_path, hash] : old_state["res"]) {
            if (next_state.find("res|" + old_path) == next_state.end()) {
                results.deleted_files["res"].push_back(fs::path(old_path));
                results.res_changed = true;
            }
        }

        for (auto const& [old_path, hash] : old_state["asset"]) {
            if (next_state.find("asset|" + old_path) == next_state.end()) {
                results.deleted_files["asset"].push_back(fs::path(old_path));
                results.assets_changed = true;
            }
        }

        // 7. AndroidManifest.xml Check
        fs::path manifest_path = MkapkEnv::resolve_path(config.manifest);
        std::string manifest_hash = get_file_hash(manifest_path);
        next_state["meta|manifest"] = manifest_hash;
        results.manifest_changed = (manifest_hash != old_state["meta"]["manifest"]) || results.mode_switched;

        // 8. Proguard Rules Check
        fs::path pg_rules_path = MkapkEnv::resolve_path(config.proguard_rules);
        std::string pg_hash = fs::exists(pg_rules_path) ? get_file_hash(pg_rules_path) : "";
        next_state["meta|proguard"] = pg_hash;
        results.proguard_changed = (pg_hash != old_state["meta"]["proguard"]) || results.mode_switched;

        // 9. AndResGuard Configuration Check
        fs::path andres_config = fs::current_path() / "andresguard-config.xml";
        if (!fs::exists(andres_config)) {
            andres_config = fs::current_path() / "andresguard.xml";
        }
        std::string andres_hash = fs::exists(andres_config) ? get_file_hash(andres_config) : "";
        next_state["meta|andresguard"] = andres_hash;
        results.andresguard_changed = (andres_hash != old_state["meta"]["andresguard"]) || results.mode_switched;

        // 10. AAPT2 R.txt Symbol Mapping Check
        fs::path r_txt_path = build_dir / "R.txt";
        std::string r_txt_hash = fs::exists(r_txt_path) ? get_file_hash(r_txt_path) : "";
        next_state["meta|r_txt"] = r_txt_hash;
        results.r_txt_changed = (r_txt_hash != old_state["meta"]["r_txt"]) || results.mode_switched;

        // 11. Configuration (config.json) Check
        fs::path config_json_path = fs::current_path() / "config.json";
        std::string config_hash = fs::exists(config_json_path) ? get_file_hash(config_json_path) : "";
        next_state["meta|config"] = config_hash;
        results.config_changed = (config_hash != old_state["meta"]["config"]) || results.mode_switched;
        bool config_changed = results.config_changed;

        // 12. General Source Modification Flag
        bool has_source_changes = !results.deleted_files["src"].empty();
        for (const auto& [lang, files] : results.changed_files) {
            if (!files.empty()) {
                has_source_changes = true;
                break;
            }
        }
        results.src_changed = has_source_changes;

        // 13. ACTIONABLE DECISION DIRECTIVES

        // Manifest, resource, or configuration changes require an aapt2 link pass
        results.needs_manifest_relink = results.manifest_changed || results.res_changed || config_changed || force_all;

        // JVM sources recompile if code changed, public resource IDs shifted, or config altered
        results.needs_jvm_compile = results.src_changed || results.r_txt_changed || config_changed || force_all;

        // Assets, manifest modifications, or config changes require repackaging
        results.needs_repackage = results.assets_changed || results.needs_manifest_relink || config_changed || force_all;

        // Dexing and Obfuscation directives
        if (is_release) {
            results.needs_dex_rebuild = results.proguard_changed || results.needs_jvm_compile || config_changed || force_all;
            results.needs_resource_obfuscation = results.andresguard_changed || results.res_changed || results.manifest_changed || config_changed || force_all;
        } else {
            results.needs_dex_rebuild = results.needs_jvm_compile || config_changed || force_all;
            results.needs_resource_obfuscation = false;
        }

        if (results.needs_dex_rebuild || results.needs_resource_obfuscation) {
            results.needs_repackage = true;
        }

        return {results, next_state};
    }
};

/**
 * SECTION 3: PUBLIC INTERFACE EXPORTS
 */
std::pair<BuildResults, std::map<std::string, std::string>> check_changes(
    const fs::path& build_dir,
    const MkapkConfig& config,
    bool force_all,
    bool is_release)
{
    IncrementalChangeChecker checker;
    return checker.detect_changes(build_dir, config, force_all, is_release);
}

void save_state(const fs::path& build_dir, const std::map<std::string, std::string>& next_state, bool is_release) {
    fs::path state_file = get_profile_state_path(build_dir, is_release);

    std::ofstream f(state_file);
    if (!f.is_open()) {
        std::cerr << "!! Warning: Failed to persist project state verification maps to: " << state_file.filename().string() << std::endl;
        return;
    }

    for (auto const& [key, hash] : next_state) {
        f << key << "|" << hash << "|\n";
    }
}
