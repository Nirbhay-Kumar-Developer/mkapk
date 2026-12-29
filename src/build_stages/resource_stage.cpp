#include <vector>
#include <sstream>
#include <iomanip>
#include <filesystem>
#include <map>
#include <string>
#include <utility>

#include "pipeline_stage.hpp"
#include "mkapk_extractor.hpp"
#include "mkapk_result.hpp"
#include "mkapk_tools.hpp"

namespace fs = std::filesystem;

Result<void> ResourceStage::execute(const MkapkConfig& config, PipelineContext& ctx) {
    fs::path flat_dir = ctx.build_dir / "flat_res";
    fs::create_directories(flat_dir);

    // 1. Invalidate flat_res cache if config or build profile mode switched
    if (ctx.diff.mode_switched || ctx.diff.config_changed || ctx.force_all) {
        if (fs::exists(flat_dir)) {
            fs::remove_all(flat_dir);
            fs::create_directories(flat_dir);
        }
    }

    // 2. Gather extracted AAR dependency resource folders from dependencies.txt
    auto dep_artifacts = MkapkExtractor::load_project_dependencies(ctx.build_dir);
    std::vector<fs::path> lib_res_dirs = std::move(dep_artifacts.res_directories);

    bool missing_flata = false;

    // With extracted_aar/, extra_res is: <group_path>/<artifactId>/<version>/extracted_aar/res
    for (const auto& extra_res : lib_res_dirs) {
        std::string lib_name = extra_res.parent_path().parent_path().parent_path().filename().string();
        std::string lib_version = extra_res.parent_path().parent_path().filename().string();
        fs::path lib_out_arc = flat_dir / (lib_name + "_" + lib_version + ".flata");

        if (!fs::exists(lib_out_arc)) {
            missing_flata = true;
            break;
        }
    }

    bool needs_compile = ctx.diff.res_changed ||
                         ctx.diff.config_changed ||
                         ctx.diff.mode_switched ||
                         ctx.force_all ||
                         missing_flata;

    bool needs_link = ctx.diff.needs_manifest_relink ||
                      ctx.diff.config_changed ||
                      ctx.diff.mode_switched ||
                      ctx.force_all ||
                      !fs::exists(ctx.build_dir / "unsigned.apk");

    if (!needs_compile && !needs_link) {
        return Result<void>::success();
    }

    // 3. Compile modified or all resources into .flat / .flata files
    if (needs_compile) {
        auto del_res_it = ctx.diff.deleted_files.find("res");
        bool has_deleted_res = (del_res_it != ctx.diff.deleted_files.end() && !del_res_it->second.empty());

        // If any app resource was deleted, clear compiled app .flat files (keep library .flata)
        // and force a full app resource compile so deleted resources are not linked from cache.
        if (has_deleted_res && fs::exists(flat_dir)) {
            for (const auto& entry : fs::directory_iterator(flat_dir)) {
                if (entry.is_regular_file() && entry.path().extension() == ".flat") {
                    std::error_code ec;
                    fs::remove(entry.path(), ec);
                }
            }
        }

        // Force full pass (pass nullptr for changed_resources) if config, profile, or deletions occurred
        const std::vector<fs::path>* changed_ptr =
            (ctx.diff.res_changed && !has_deleted_res && !ctx.diff.config_changed && !ctx.diff.mode_switched && !ctx.force_all)
            ? &ctx.diff.changed_resources
            : nullptr;

        auto comp_res = compile_resources(
            ctx.tools["aapt2"],
            ctx.res_dir,
            ctx.build_dir,
            ctx.run_func,
            changed_ptr,
            lib_res_dirs,
            config.compilation_flags.resources
        );
        if (comp_res.is_err()) return comp_res;
    }

    // 4. Resource linking
    if (needs_link) {
        auto link_res = link_manifest(
            ctx.tools["aapt2"],
            ctx.build_dir / "unsigned.apk",
            ctx.android_jar,
            ctx.active_manifest_path,
            ctx.build_dir,
            ctx.src_dir,
            ctx.run_func,
            !ctx.is_release
        );
        if (link_res.is_err()) return link_res;
    }

    return Result<void>::success();
}
