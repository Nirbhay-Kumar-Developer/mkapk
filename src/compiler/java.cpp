#include <vector>
#include <string>
#include <filesystem>
#include <algorithm>

#include "mkapk_tools.hpp"
#include "mkapk_result.hpp"

namespace fs = std::filesystem;

Result<void> compile_incremental_java(
    const std::string& version,
    const std::vector<std::string>& flags,
    const fs::path& android_jar,
    const fs::path& out_dir,
    const std::vector<fs::path>& changed_files,
    RunFunc run_func,
    const std::vector<fs::path>& extra_dependency_jars,
    const std::vector<fs::path>& annotation_processor_jars)
{
    if (changed_files.empty()) return Result<void>::success();

    fs::create_directories(out_dir);

    std::vector<std::string> cp_components;
    cp_components.push_back(fs::absolute(android_jar).string());
    cp_components.push_back(fs::absolute(out_dir).string());

    for (const auto& jar : extra_dependency_jars) {
        if (fs::exists(jar)) {
            cp_components.push_back(fs::absolute(jar).string());
        }
    }

    fs::path libs_dir = "libs";
    if (fs::exists(libs_dir)) {
        for (const auto& entry : fs::recursive_directory_iterator(libs_dir)) {
            if (entry.is_regular_file() && entry.path().extension() == ".jar") {
                std::string abs_jar = fs::absolute(entry.path()).string();
                if (std::find(cp_components.begin(), cp_components.end(), abs_jar) == cp_components.end()) {
                    cp_components.push_back(abs_jar);
                }
            }
        }
    }

    std::string cp_str = "";
    for (size_t i = 0; i < cp_components.size(); ++i) {
        cp_str += cp_components[i] + (i == cp_components.size() - 1 ? "" : ":");
    }

    std::vector<std::string> args = {
        "javac",
        "--release", version,
        "-encoding", "UTF-8",
        "-classpath", cp_str,
        "-d", fs::absolute(out_dir).string(),
    };

    if (!annotation_processor_jars.empty()) {
        std::vector<std::string> proc_components;
        for (const auto& pjar : annotation_processor_jars) {
            if (fs::exists(pjar)) {
                std::string abs_pjar = fs::absolute(pjar).string();
                if (std::find(proc_components.begin(), proc_components.end(), abs_pjar) == proc_components.end()) {
                    proc_components.push_back(abs_pjar);
                }
            }
        }
        if (!proc_components.empty()) {
            std::string proc_cp;
            for (size_t i = 0; i < proc_components.size(); ++i) {
                proc_cp += proc_components[i] + (i == proc_components.size() - 1 ? "" : ":");
            }
            args.push_back("-processorpath");
            args.push_back(proc_cp);
        }
    }

    if (!flags.empty()) {
        args.insert(args.end(), flags.begin(), flags.end());
    }

    for (const auto& src_file : changed_files) {
        args.push_back(fs::absolute(src_file).string());
    }

    auto res = run_func(args, "Incremental Java compilation (javac) failed");
    if (res.is_err()) return res;

    return Result<void>::success();
}
