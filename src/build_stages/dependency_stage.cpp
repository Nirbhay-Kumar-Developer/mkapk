#include <vector>
#include <algorithm>
#include <fstream>
#include <sstream>
#include <filesystem>
#include <string>

#include "pipeline_stage.hpp"
#include "mkapk_resolver.hpp"
#include "mkapk_extractor.hpp"
#include "mkapk_manifest_merger.hpp"
#include "mkapk_ui.hpp"
#include "mkapk_tools.hpp"
#include "mkapk_config.hpp"
#include "mkapk_result.hpp"

namespace fs = std::filesystem;

Result<void> DependencyStage::execute(const MkapkConfig& config, PipelineContext& ctx) {
    ctx.active_manifest_path = ctx.manifest_path;
    ctx.compose_plugin_jars.clear();
    ctx.annotation_processor_jars.clear();

    // Resolve Jetpack Compose compiler plugin & its Maven dependencies separately from app runtime deps
    fs::path compose_hash_file = ctx.build_dir / ".hashes" / "compose.hash";
    fs::path compose_manifest_file = ctx.build_dir / "compose_plugin.txt";
    if (config.compose_enabled) {
        std::string compose_coord = MkapkEnv::get_compose_compiler_coordinate();
        if (compose_coord.empty()) {
            return Result<void>::error("COMPOSE_ENABLED is true, but Kotlin compiler version could not be detected.");
        }

        fs::create_directories(compose_hash_file.parent_path());
        std::string cached_compose_coord;
        if (fs::exists(compose_hash_file)) {
            std::ifstream chf(compose_hash_file);
            std::getline(chf, cached_compose_coord);
            if (!cached_compose_coord.empty() && cached_compose_coord.back() == '\r') {
                cached_compose_coord.pop_back();
            }
        }

        std::vector<fs::path> cached_plugin_jars;
        bool missing_plugin_jar = false;
        if (fs::exists(compose_manifest_file)) {
            std::ifstream cmf(compose_manifest_file);
            std::string line;
            while (std::getline(cmf, line)) {
                if (!line.empty() && line.back() == '\r') line.pop_back();
                if (line.empty()) continue;
                fs::path jar_path(line);
                if (!fs::exists(jar_path)) {
                    missing_plugin_jar = true;
                }
                cached_plugin_jars.push_back(jar_path);
            }
        } else {
            missing_plugin_jar = true;
        }

        if (cached_compose_coord != compose_coord || cached_plugin_jars.empty() || missing_plugin_jar || ctx.force_all) {
            UI::stage("Resolver", "Resolving Jetpack Compose compiler plugin (" + compose_coord + ")...");
            auto resolved_compose = MkapkResolver::resolve_dependencies({compose_coord}, config);
            if (resolved_compose.empty()) {
                return Result<void>::error("Failed to resolve Jetpack Compose compiler plugin from Maven: " + compose_coord);
            }

            std::sort(resolved_compose.begin(), resolved_compose.end());
            resolved_compose.erase(std::unique(resolved_compose.begin(), resolved_compose.end()), resolved_compose.end());

            std::ofstream cmf(compose_manifest_file);
            for (const auto& artifact : resolved_compose) {
                fs::path p(artifact);
                if (p.extension() == ".jar" && fs::exists(p)) {
                    ctx.compose_plugin_jars.push_back(p);
                    if (cmf.is_open()) cmf << artifact << "\n";
                }
            }
            cmf.close();

            if (ctx.compose_plugin_jars.empty()) {
                fs::remove(compose_manifest_file);
                return Result<void>::error("Resolved Jetpack Compose artifacts contained no valid JAR files: " + compose_coord);
            }

            std::ofstream chf(compose_hash_file);
            if (chf.is_open()) {
                chf << compose_coord << "\n";
            }
        } else {
            ctx.compose_plugin_jars = std::move(cached_plugin_jars);
        }
    } else {
        fs::remove(compose_manifest_file);
        fs::remove(compose_hash_file);
    }

    // Resolve annotation processor / compiler plugin dependencies separately (never added to runtime/R8/DEX)
    fs::path plugins_hash_file = ctx.build_dir / ".hashes" / "plugins.hash";
    fs::path plugins_manifest_file = ctx.build_dir / "plugins.txt";
    if (!config.plugins.empty()) {
        fs::create_directories(plugins_hash_file.parent_path());
        std::stringstream plugins_ss;
        for (const auto& plug : config.plugins) {
            plugins_ss << plug << "\n";
        }
        std::string current_plugins_hash = std::to_string(std::hash<std::string>{}(plugins_ss.str()));

        std::string cached_plugins_hash;
        if (fs::exists(plugins_hash_file)) {
            std::ifstream phf(plugins_hash_file);
            phf >> cached_plugins_hash;
        }

        std::vector<fs::path> cached_plugin_jars;
        bool missing_proc_jar = false;
        if (fs::exists(plugins_manifest_file)) {
            std::ifstream pmf(plugins_manifest_file);
            std::string line;
            while (std::getline(pmf, line)) {
                if (!line.empty() && line.back() == '\r') line.pop_back();
                if (line.empty()) continue;
                fs::path jar_path(line);
                if (!fs::exists(jar_path)) {
                    missing_proc_jar = true;
                }
                cached_plugin_jars.push_back(jar_path);
            }
        } else {
            missing_proc_jar = true;
        }

        if (current_plugins_hash != cached_plugins_hash || cached_plugin_jars.empty() || missing_proc_jar || ctx.diff.config_changed || ctx.force_all) {
            UI::stage("Resolver", "Resolving annotation processors (PLUGINS)...");
            auto resolved_plugins = MkapkResolver::resolve_dependencies(config.plugins, config);
            if (resolved_plugins.empty()) {
                return Result<void>::error("Failed to resolve annotation processors specified in PLUGINS.");
            }

            std::sort(resolved_plugins.begin(), resolved_plugins.end());
            resolved_plugins.erase(std::unique(resolved_plugins.begin(), resolved_plugins.end()), resolved_plugins.end());

            if (!MkapkExtractor::extract_all(resolved_plugins)) {
                return Result<void>::error("Failed to unpack one or more AAR artifacts from PLUGINS.");
            }

            std::ofstream pmf(plugins_manifest_file);
            for (const auto& artifact : resolved_plugins) {
                fs::path ap(artifact);
                fs::path jar_to_add;
                if (ap.extension() == ".jar" && fs::exists(ap)) {
                    jar_to_add = ap;
                } else if (ap.extension() == ".aar") {
                    fs::path extracted_jar = ap.parent_path() / "extracted_aar" / "classes.jar";
                    if (fs::exists(extracted_jar)) {
                        jar_to_add = extracted_jar;
                    }
                }
                if (!jar_to_add.empty()) {
                    ctx.annotation_processor_jars.push_back(jar_to_add);
                    if (pmf.is_open()) pmf << jar_to_add.string() << "\n";
                }
            }
            pmf.close();

            std::ofstream phf(plugins_hash_file);
            if (phf.is_open()) {
                phf << current_plugins_hash << "\n";
            }
        } else {
            ctx.annotation_processor_jars = std::move(cached_plugin_jars);
        }
    } else {
        fs::remove(plugins_manifest_file);
        fs::remove(plugins_hash_file);
    }

    if (config.dependencies.empty()) {
        fs::remove(ctx.build_dir / "dependencies.txt");
        fs::remove(ctx.build_dir / ".hashes" / "deps.hash");
        return Result<void>::success();
    }

    fs::path dep_hash_file = ctx.build_dir / ".hashes" / "deps.hash";
    fs::path deps_manifest_file = ctx.build_dir / "dependencies.txt";
    fs::create_directories(dep_hash_file.parent_path());

    // 1. Compute configuration hash of requested dependencies
    std::stringstream deps_ss;
    for (const auto& dep : config.dependencies) {
        deps_ss << dep << "\n";
    }

    std::hash<std::string> hasher;
    std::string current_deps_hash = std::to_string(hasher(deps_ss.str()));

    std::string cached_deps_hash = "";
    if (fs::exists(dep_hash_file)) {
        std::ifstream hf(dep_hash_file);
        hf >> cached_deps_hash;
    }

    // Invalidate if the dependency array or overall config changed, or on full build
    bool deps_config_changed = (current_deps_hash != cached_deps_hash) || ctx.diff.config_changed || ctx.force_all;

    // 2. Read dependencies.txt if it already exists
    std::vector<std::string> cached_artifacts;
    bool missing_cached_files = false;

    if (fs::exists(deps_manifest_file)) {
        std::ifstream mf(deps_manifest_file);
        std::string line;
        while (std::getline(mf, line)) {
            if (line.empty()) continue;
            // Trim carriage return if present
            if (line.back() == '\r') line.pop_back();

            if (!fs::exists(line)) {
                missing_cached_files = true;
            }
            cached_artifacts.push_back(line);
        }
    } else {
        missing_cached_files = true;
    }

    // 3. Resolve dependencies if configuration changed or cached artifacts are missing on disk
    if (deps_config_changed || cached_artifacts.empty() || missing_cached_files) {
        UI::stage("Resolver", "Resolving project dependencies...");
        ctx.all_resolved_artifacts = MkapkResolver::resolve_dependencies(config.dependencies, config);

        if (ctx.all_resolved_artifacts.empty()) {
            return Result<void>::error("Resolver returned no artifacts for the specified dependencies.");
        }

        // De-duplicate paths
        std::sort(ctx.all_resolved_artifacts.begin(), ctx.all_resolved_artifacts.end());
        auto last = std::unique(ctx.all_resolved_artifacts.begin(), ctx.all_resolved_artifacts.end());
        ctx.all_resolved_artifacts.erase(last, ctx.all_resolved_artifacts.end());

        // Unpack archives (AARs) and validate cache hashes; fail fast if any archive is corrupted
        if (!MkapkExtractor::extract_all(ctx.all_resolved_artifacts)) {
            return Result<void>::error("Failed to unpack or validate one or more AAR dependencies.");
        }

        // Save resolved list to the project build cache
        MkapkExtractor::save_project_dependencies(ctx.build_dir, ctx.all_resolved_artifacts);

        // Write configuration hash to persist state only after successful resolution and extraction
        std::ofstream hf(dep_hash_file);
        if (hf.is_open()) {
            hf << current_deps_hash << "\n";
            hf.close();
        }
    } else {
        ctx.all_resolved_artifacts = cached_artifacts;

        // Ensure all cached AARs have their classes.jar and res/ unpacked and verified
        if (!MkapkExtractor::extract_all(ctx.all_resolved_artifacts)) {
            return Result<void>::error("Failed to unpack or validate one or more cached AAR dependencies.");
        }
    }

    // 4. Merge AndroidManifest.xml
    fs::path merged_manifest_output = ctx.build_dir / "AndroidManifest.xml";

    bool manifest_src_changed = ctx.diff.manifest_changed;
    bool merged_manifest_missing = !fs::exists(merged_manifest_output);

    // Trigger manifest merging if source manifest, dependencies, config (min/target SDK), or output is missing
    if (manifest_src_changed || deps_config_changed || ctx.diff.config_changed || merged_manifest_missing || ctx.force_all) {
        bool merge_success = MkapkManifestMerger::merge_manifests(
            ctx.manifest_path.string(),
            merged_manifest_output.string(),
            ctx.all_resolved_artifacts,
            config.min_sdk,
            config.target_sdk
        );

        if (merge_success) {
            ctx.active_manifest_path = merged_manifest_output;
        } else {
            return Result<void>::error("Manifest merger failed. Check library dependencies and AndroidManifest.xml formatting.");
        }
    } else {
        ctx.active_manifest_path = merged_manifest_output;
    }

    return Result<void>::success();
}
