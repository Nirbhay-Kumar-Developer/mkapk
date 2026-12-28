#include <zip.h>
#include <vector>
#include <string>
#include <filesystem>
#include <fstream>
#include <system_error>
#include <future>
#include <algorithm>
#include <sstream>
#include <cerrno>
#include <fcntl.h>
#include <unistd.h>

#include "mkapk_extractor.hpp"
#include "mkapk_tools.hpp"
#include "mkapk_ui.hpp"

namespace fs = std::filesystem;

namespace MkapkExtractor {

static bool is_within_root(const fs::path& root, const fs::path& target) {
    fs::path canonical_root = fs::weakly_canonical(root);
    fs::path canonical_target = fs::weakly_canonical(target);

    auto [it_root, it_target] = std::mismatch(
        canonical_root.begin(), canonical_root.end(),
        canonical_target.begin(), canonical_target.end()
    );

    return (it_root == canonical_root.end());
}

static bool extract_zip_entry(zip_t* archive, zip_uint64_t index, const fs::path& dest_path) {
    zip_file_t* file = zip_fopen_index(archive, index, 0);
    if (!file) return false;

    // Create parent directories with secure permissions
    std::error_code ec;
    fs::path parent = dest_path.parent_path();
    if (!fs::exists(parent)) {
        fs::create_directories(parent, ec);
        if (ec) {
            zip_fclose(file);
            return false;
        }
    }

    // O_NOFOLLOW atomically refuses to open or overwrite a symlink (eliminates TOCTOU)
    int fd = ::open(dest_path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW, 0644);
    if (fd < 0) {
        zip_fclose(file);
        return false;
    }

    char buffer[16384];
    zip_int64_t bytes_read;
    bool write_ok = true;
    while ((bytes_read = zip_fread(file, buffer, sizeof(buffer))) > 0) {
        ssize_t total_written = 0;
        while (total_written < bytes_read) {
            ssize_t written = ::write(fd, buffer + total_written, static_cast<size_t>(bytes_read - total_written));
            if (written < 0) {
                if (errno == EINTR) continue;
                write_ok = false;
                break;
            }
            total_written += written;
        }
        if (!write_ok) break;
    }

    if (bytes_read < 0) {
        write_ok = false;
    }

    if (::close(fd) != 0) {
        write_ok = false;
    }

    zip_fclose(file);
    return write_ok;
}

bool extract_aar(const std::string& aar_path) {
    fs::path aar(aar_path);
    if (!fs::exists(aar)) {
        UI::error("AAR file does not exist", aar_path);
        return false;
    }

    fs::path dep_dir = aar.parent_path();
    fs::path dest_dir = dep_dir / "extracted_aar";
    fs::path hash_file = dep_dir / "extracted_aar.hash";
    std::string lib_identifier = aar.stem().string();

    // 1. Cache Validation: check hash and AndroidManifest.xml (classes.jar is optional in AARs)
    if (fs::exists(dest_dir) && fs::exists(hash_file)) {
        std::ifstream hf(hash_file);
        std::string expected_hash;
        hf >> expected_hash;
        hf.close();

        std::string actual_hash = get_dir_hash(dest_dir);
        if (!expected_hash.empty() && expected_hash == actual_hash && fs::exists(dest_dir / "AndroidManifest.xml")) {
            return true;
        }
    }

    // 2. Re-extraction on Mismatch or Missing Cache
    std::error_code ec;
    if (fs::exists(dest_dir)) {
        fs::remove_all(dest_dir, ec);
    }
    if (fs::exists(hash_file)) {
        fs::remove(hash_file, ec);
    }

    UI::stage("Extracting AAR", lib_identifier);

    int err = 0;
    zip_t* archive = zip_open(aar.string().c_str(), 0, &err);
    if (!archive) {
        UI::error("Failed to open AAR archive: " + aar_path);
        return false;
    }

    zip_int64_t num_entries = zip_get_num_entries(archive, 0);
    bool extraction_failed = false;

    for (zip_int64_t i = 0; i < num_entries; ++i) {
        const char* name = zip_get_name(archive, i, 0);
        if (!name) continue;

        std::string entry_name(name);

        if (!entry_name.empty() && entry_name.back() == '/') {
            continue;
        }

        // Reject absolute paths, backslashes, NUL bytes, and '..' traversal outright
        if (entry_name.empty() ||
            entry_name.front() == '/' ||
            entry_name.find('\\') != std::string::npos ||
            entry_name.find('\0') != std::string::npos) {
            UI::error("Blocked unsafe path in AAR", entry_name);
            extraction_failed = true;
            break;
        }

        std::vector<std::string> parts;
        std::stringstream ss(entry_name);
        std::string part;
        bool has_traversal = false;
        while (std::getline(ss, part, '/')) {
            if (part == "..") {
                has_traversal = true;
                break;
            }
            if (part.empty() || part == ".") continue;
            parts.push_back(part);
        }
        if (has_traversal) {
            UI::error("Blocked Zip Slip traversal attempt in AAR", entry_name);
            extraction_failed = true;
            break;
        }
        std::string safe_name;
        for (size_t pi = 0; pi < parts.size(); ++pi) {
            if (pi > 0) safe_name += "/";
            safe_name += parts[pi];
        }

        if (safe_name == "AndroidManifest.xml" ||
            safe_name == "classes.jar" ||
            safe_name == "proguard.txt" ||
            safe_name == "R.txt" ||
            safe_name.rfind("res/", 0) == 0 ||
            safe_name.rfind("jni/", 0) == 0 ||
            safe_name.rfind("libs/", 0) == 0 ||
            safe_name.rfind("assets/", 0) == 0) {

            fs::path target_path = dest_dir / safe_name;

            // Guard against Zip Slip path traversal (use normalized name)
            if (!is_within_root(dest_dir, target_path)) {
                UI::error("Blocked Zip Slip traversal attempt in AAR", entry_name);
                extraction_failed = true;
                break;
            }

            if (!extract_zip_entry(archive, i, target_path)) {
                extraction_failed = true;
                break;
            }
            // Defense-in-depth symlink check
            if (fs::is_symlink(target_path)) {
                UI::error("Extracted file is a symlink (potential attack)", entry_name);
                extraction_failed = true;
                break;
            }
        }
    }

    zip_close(archive);

    // Fail only if zip extraction errored or AndroidManifest.xml is missing
    if (extraction_failed || !fs::exists(dest_dir / "AndroidManifest.xml")) {
        UI::error("Failure in AAR extraction for " + lib_identifier);
        fs::remove_all(dest_dir, ec);
        fs::remove(hash_file, ec);
        return false;
    }

    // 3. Compute Hash of Extracted Directory and Write Marker
    std::string computed_hash = get_dir_hash(dest_dir);
    if (computed_hash.empty()) {
        UI::error("Failed to compute directory hash for " + lib_identifier);
        fs::remove_all(dest_dir, ec);
        fs::remove(hash_file, ec);
        return false;
    }

    std::ofstream out_hash(hash_file);
    if (!out_hash.is_open()) {
        UI::error("Failed to persist hash for " + lib_identifier);
        return false;
    }
    out_hash << computed_hash << "\n";
    out_hash.close();

    return true;
}

bool extract_all(const std::vector<std::string>& resolved_paths) {
    std::vector<std::future<bool>> tasks;
    for (const auto& path_str : resolved_paths) {
        fs::path p(path_str);
        if (p.extension() == ".aar") {
            tasks.push_back(std::async(std::launch::async, [path_str]() {
                return extract_aar(path_str);
            }));
        }
    }

    bool all_success = true;
    for (auto& task : tasks) {
        if (!task.get()) {
            all_success = false;
        }
    }
    return all_success;
}

void save_project_dependencies(const fs::path& build_dir, const std::vector<std::string>& artifacts) {
    fs::path deps_file = build_dir / "dependencies.txt";
    std::ofstream out(deps_file);
    if (!out.is_open()) return;

    for (const auto& item : artifacts) {
        if (!item.empty()) {
            out << item << "\n";
        }
    }
}

DependencyArtifacts load_project_dependencies(const fs::path& build_dir) {
    DependencyArtifacts result;
    fs::path deps_file = build_dir / "dependencies.txt";
    if (!fs::exists(deps_file)) return result;

    std::ifstream in(deps_file);
    std::string line;
    while (std::getline(in, line)) {
        if (line.empty()) continue;
        fs::path p(line);
        if (!fs::exists(p)) continue;

        result.all_artifacts.push_back(p);

        if (p.extension() == ".jar") {
            result.jvm_classpath_jars.push_back(p);
        } else if (p.extension() == ".aar") {
            fs::path aar_dir = p.parent_path() / "extracted_aar";

            // 1. Core bytecode JAR
            fs::path classes_jar = aar_dir / "classes.jar";
            if (fs::exists(classes_jar)) {
                result.jvm_classpath_jars.push_back(classes_jar);
            }

            // 2. Secondary embedded JARs (e.g., libs/repackaged.jar)
            fs::path inner_libs = aar_dir / "libs";
            if (fs::exists(inner_libs) && fs::is_directory(inner_libs)) {
                for (const auto& entry : fs::directory_iterator(inner_libs)) {
                    if (entry.is_regular_file() && entry.path().extension() == ".jar") {
                        result.jvm_classpath_jars.push_back(entry.path());
                    }
                }
            }

            // 3. Android resources
            fs::path res_dir = aar_dir / "res";
            if (fs::exists(res_dir) && !fs::is_empty(res_dir)) {
                result.res_directories.push_back(res_dir);
            }

            // 4. Android manifest
            fs::path manifest = aar_dir / "AndroidManifest.xml";
            if (fs::exists(manifest)) {
                result.manifests.push_back(manifest);
            }

            // 5. Android assets
            fs::path assets_dir = aar_dir / "assets";
            if (fs::exists(assets_dir) && fs::is_directory(assets_dir) && !fs::is_empty(assets_dir)) {
                result.assets_directories.push_back(assets_dir);
            }
        }
    }
    return result;
}

} // namespace MkapkExtractor
