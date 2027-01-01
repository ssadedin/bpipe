/*
 * Copyright (c) Murdoch Childrens Research Institute and Contributers
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * Redistributions of source code must retain the above copyright notice, this
 * list of conditions and the following disclaimer.
 *
 * Redistributions in binary form must reproduce the above copyright notice, this
 * list of conditions and the following disclaimer in the documentation and/or
 * other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package bpipe

import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.Paths
import java.util.regex.Pattern

import bpipe.storage.LocalFileSystemStorageLayer
import groovy.transform.CompileStatic
import groovy.util.logging.Log

/**
 * Describes how the outputs of a single command will be satisfied from stub
 * files instead of by running the command.
 * <p>
 * A plan is created by {@link StubOutputs#plan} at the time the command is
 * created (in {@link PipelineContext#async}), but is only acted on at the very
 * last moment, in {@link bpipe.executor.ThrottledDelegatingCommandExecutor#doStart},
 * after all the late-bound processing of the command (resource allocation,
 * memory / thread substitution, container and environment wrapping) has
 * happened. That way stubbing exercises as much of the pipeline as possible: the
 * only thing skipped is the actual execution of the command.
 *
 * @author ssadedin
 */
@CompileStatic
class StubPlan implements Serializable {

    public static final long serialVersionUID = 0L

    /**
     * Map of canonical output path => stub file that will be copied to create it.
     * Ordering follows the command's outputs so that the generated script is stable.
     */
    LinkedHashMap<String,String> files = new LinkedHashMap()

    /**
     * Map of canonical output path => the stub directory the file was found in.
     * This is recorded in the output meta data so that a later run can tell whether
     * an output came from a stub file (and from which stub directory).
     */
    Map<String,String> sources = [:]

    /**
     * Index files to copy along with each output: canonical output path => (canonical
     * index path => stub index file). These are not outputs of the command, so they
     * are not tracked in output meta data or dependencies: they are simply copied if
     * present, immediately after the file they index (see {@link StubOutputs#findStubIndexes}).
     */
    Map<String,LinkedHashMap<String,String>> indexes = [:]

    /**
     * @return  the paths (relative to the run directory where possible) of the index
     *          files that will be copied, for display
     */
    List<String> getIndexFiles() {
        List<String> result = []
        if(indexes == null) // plan serialized by a version without index support
            return result
        for(Map<String,String> outputIndexes in indexes.values()) {
            for(String path in outputIndexes.keySet())
                result << (StubOutputs.relativePath(path) ?: path)
        }
        return result
    }

    /**
     * Distinct stub directories that contributed to this plan, for display
     */
    List<String> getStubDirs() {
        new ArrayList<String>(sources.values()).unique(false)
    }

    /**
     * @return the stub directory that the given output will be copied from,
     *         or null if the output is not part of this plan
     */
    String sourceFor(PipelineFile output) {
        sources[StubOutputs.canonicalPath(output)]
    }

    /**
     * Create the shell script that copies the stub files into place.
     * <p>
     * The original command is embedded as a comment so that anything that records
     * the command text (the command log, output meta data, the report) still shows
     * what would have run. Note that timestamps are deliberately NOT preserved
     * (no <code>cp -p</code>): the copies must be newer than the stage's inputs
     * or they will be treated as out of date.
     */
    String toScript(String originalCommand) {
        List<String> lines = []
        lines << "# Bpipe: outputs copied from stub directory ${stubDirs.join(', ')}".toString()
        lines << "# The following command was NOT executed:"
        originalCommand.readLines().each { String line -> lines << "#     " + line }
        lines << "set -e"
        files.each { String output, String stubbed ->
            if(new File(stubbed).isDirectory()) {
                // Copy the contents rather than the directory itself so that an existing
                // output directory does not end up with the stub directory nested inside it
                lines << "mkdir -p ${quote(output)}".toString()
                lines << "cp -R ${quote(stubbed + '/.')} ${quote(output + '/')}".toString()
            }
            else {
                lines << "mkdir -p ${quote(new File(output).parent)}".toString()
                lines << "cp ${quote(stubbed)} ${quote(output)}".toString()

                // Indexes are copied after the file they index, so that they end up newer
                // than it (tools such as samtools warn about an index older than its file)
                indexes?.get(output)?.each { String index, String stubIndex ->
                    lines << "cp ${quote(stubIndex)} ${quote(index)}".toString()
                }
            }
        }
        return lines.join('\n') + '\n'
    }

    @CompileStatic
    static String quote(String value) {
        "'" + value.replace("'", "'\\''") + "'"
    }
}

/**
 * Support for running a pipeline with "stub" outputs (<code>--stubs &lt;dir&gt;</code>).
 * <p>
 * A stub directory mirrors the directory hierarchy that the pipeline sees from
 * its run directory. Before a command is executed, each of its outputs is looked up
 * by its path relative to the run directory in each stub directory (first match wins).
 * If <i>all</i> of the command's outputs are found, the command is not executed: the
 * stub files are copied into place instead, and the command that would have run is
 * printed. If only some are found, the command runs normally and a warning is printed,
 * since a mixture of stubbed and real outputs from one command is unlikely to be coherent.
 * <p>
 * This lets a pipeline under development skip expensive steps, and lets tests present
 * specific data features (e.g. QC failures) to downstream stages without needing full
 * end-to-end data that produces them.
 * <p>
 * When an output is copied, known index files for it (eg: <code>.bai</code> for a
 * <code>.bam</code>) that are present alongside it in the same stub directory are copied
 * too, even though they are not declared outputs (see {@link #findStubIndexes}).
 * <p>
 * Wildcard outputs (eg: <code>produce("*.vcf")</code>, which arrive here as
 * {@link GlobPipelineFile}s) are supported in a deliberately loose form: <i>every</i> file in
 * the corresponding stub directory that matches the wildcard is treated as a stub
 * output, since there is no explicit file name to look up. See {@link #findStubGlob}.
 * <p>
 * Outputs created from stub files are marked in their output meta data
 * ({@link OutputMetaData#stagedFrom}), so that a subsequent run that does not use the
 * same stub directory treats them as out of date rather than silently reusing
 * dummy data (see {@link #findOutOfDate}).
 * <p>
 * Dev mode can also stub a stage, interactively: that is a separate mechanism, which creates
 * placeholder files and is recorded in {@link OutputMetaData#stub}.
 *
 * @author ssadedin
 */
@Log
class StubOutputs {

    /**
     * Default index file extensions, by the extension of the file they index. User
     * configuration (<code>stubs { indexes = [...] }</code> in bpipe.config) is merged
     * over these by extension, so that adding one type does not lose the others, and an
     * empty list disables one.
     * <p>
     * Each index extension is tried in both common naming conventions: appended to the full
     * file name (<code>x.bam.bai</code>) and replacing the matched extension
     * (<code>x.bai</code>). Since an index is only copied if it exists, trying a convention
     * that is not used for a type is harmless.
     */
    final static Map<String,List<String>> DEFAULT_INDEXES = [
        'bam'      : ['bai', 'csi'],
        'cram'     : ['crai'],
        'vcf'      : ['idx'],
        'vcf.gz'   : ['tbi', 'csi'],
        'bcf'      : ['csi'],
        'bed.gz'   : ['tbi'],
        'gff.gz'   : ['tbi'],
        'gff3.gz'  : ['tbi'],
        'gtf.gz'   : ['tbi'],
        'fa'       : ['fai'],
        'fasta'    : ['fai'],
        'fa.gz'    : ['fai', 'gzi'],
        'fasta.gz' : ['fai', 'gzi'],
    ].asImmutable()

    /**
     * @return  the <code>stubs { }</code> section of bpipe.config, or an empty map if there is none
     */
    @CompileStatic
    static Map<String,Object> getUserSettings() {

        // Note: userConfig is null if no configuration has been loaded (eg: in unit tests)
        Map userConfig = Config.userConfig
        Object stubs = userConfig?.containsKey('stubs') ? userConfig.get('stubs') : null
        if(stubs == null)
            return [:]
        if(!(stubs instanceof Map))
            throw new PipelineError("The stubs setting in bpipe.config should be a section, eg: stubs { dirs = ['test_data/stubs'] }, but was: $stubs")

        // Copied so that looking up a setting that is absent does not add it (see ConfigObject)
        return new LinkedHashMap<String,Object>((Map<String,Object>)stubs)
    }

    /**
     * @return  the index extensions to look for, keyed by the extension of the
     *          file they index: the defaults merged with any user configuration
     */
    static Map<String,List<String>> getIndexExtensions() {

        Map<String,List<String>> result = new LinkedHashMap<String,List<String>>(DEFAULT_INDEXES)

        Object configured = getUserSettings().get('indexes')
        if(configured == null)
            return result

        if(!(configured instanceof Map))
            throw new PipelineError("The stubs.indexes setting in bpipe.config should be a map of file extension => list of index extensions, eg: [bam: ['bai']], but was: $configured")

        ((Map)configured).each { ext, indexExts ->
            List<String> values = (indexExts instanceof Collection) ? ((Collection)indexExts)*.toString() : (indexExts == null ? [] : [indexExts.toString()])
            result[stripDot(ext.toString())] = values.collect { stripDot(it) }.grep { it }
        }

        return result
    }

    @CompileStatic
    private static String stripDot(String ext) {
        ext.trim().replaceAll('^\\.', '')
    }

    /**
     * Find index files for a stub output that are present in the same stub directory as it.
     *
     * @param output        the output being stubbed
     * @param stubFile      the stub file that the output will be copied from
     * @param indexExts     index extensions, as returned by {@link #getIndexExtensions}
     *
     * @return  map of canonical index path => stub index file, in the order they were looked up
     */
    @CompileStatic
    static LinkedHashMap<String,String> findStubIndexes(PipelineFile output, File stubFile, Map<String,List<String>> indexExts) {
        findStubIndexes(canonicalPath(output), stubFile, indexExts)
    }

    /**
     * @param outputPath    canonical path of the output being stubbed
     * @see #findStubIndexes(PipelineFile, File, Map)
     */
    @CompileStatic
    static LinkedHashMap<String,String> findStubIndexes(String outputPath, File stubFile, Map<String,List<String>> indexExts) {

        LinkedHashMap<String,String> result = new LinkedHashMap()
        if(stubFile.isDirectory())
            return result

        File outputFile = new File(outputPath)
        String name = outputFile.name

        // Most specific (longest) matching extension wins, eg: vcf.gz rather than gz
        String ext = indexExts.keySet()
            .findAll { String e -> name.endsWith('.' + e) && name.length() > e.length() + 1 }
            .max { String e -> e.length() }

        if(ext == null || !indexExts[ext])
            return result

        String stem = name.substring(0, name.length() - ext.length() - 1)
        for(String indexExt in indexExts[ext]) {
            for(String indexName in [name + '.' + indexExt, stem + '.' + indexExt]) {
                File stubIndex = new File(stubFile.parentFile, indexName)
                if(stubIndex.isFile()) {
                    result[new File(outputFile.parentFile, indexName).path] = stubIndex.path
                }
            }
        }
        return result
    }

    /**
     * Configure the stub directories from a comma separated list (the <code>--stubs</code>
     * option) or a list (<code>stubs { dirs = [...] }</code> in bpipe.config).
     */
    static void configure(Object spec) {
        List<String> dirs = (spec instanceof Collection) ? ((Collection)spec)*.toString() : String.valueOf(spec).tokenize(',')
        Config.config.stubDirs = dirs*.trim().grep { it }.collect { String dir ->
            File f = new File(dir)
            if(!f.isDirectory())
                throw new PipelineError("The stub outputs directory $dir does not exist or is not a directory")
            f.canonicalPath
        }
        log.info "Configured stub output directories: ${Config.config.stubDirs}"
    }

    @CompileStatic
    static List<String> getStubDirs() {
        (List<String>)Config.config.getOrDefault('stubDirs', [])
    }

    @CompileStatic
    static boolean isEnabled() {
        !getStubDirs().isEmpty()
    }

    /**
     * Determine whether the given outputs can be satisfied from stub files.
     *
     * @return  a plan if every output was found in a stub directory, otherwise null
     */
    @CompileStatic
    static StubPlan plan(String stageName, List<PipelineFile> outputs) {

        if(!isEnabled() || !outputs)
            return null

        StubPlan plan = new StubPlan()
        List<PipelineFile> missing = []

        // Explicit outputs are processed first so that if a glob also matches one of them,
        // the explicit output determines where it is stubbed from
        List<GlobPipelineFile> globs = (List<GlobPipelineFile>)outputs.findAll { it instanceof GlobPipelineFile }
        for(PipelineFile output in outputs) {
            if(output instanceof GlobPipelineFile)
                continue
            Map.Entry<String,File> stubbed = findStub(output)
            if(stubbed == null) {
                missing << output
                continue
            }
            String canonical = canonicalPath(output)
            plan.files[canonical] = stubbed.value.path
            plan.sources[canonical] = stubbed.key
        }

        for(GlobPipelineFile glob in globs) {
            Map.Entry<String,List<File>> stubbed = findStubGlob(glob)
            if(stubbed == null) {
                missing << glob
                continue
            }
            File outputDir = globDir(glob)
            for(File stubFile in stubbed.value) {
                String canonical = new File(outputDir, stubFile.name).path
                if(plan.files.containsKey(canonical))
                    continue
                plan.files[canonical] = stubFile.path
                plan.sources[canonical] = stubbed.key
            }
        }

        if(!missing) {
            log.info "All outputs ${outputs} of command in stage $stageName are stubbed: will copy from stub directories"
            addIndexes(plan)
            warnLeftoverGlobMatches(stageName, plan, globs)
            return plan
        }

        if(plan.files) {
            String msg = "WARNING: stage $stageName has stub files for only some of its outputs " +
                         "(stubbed: ${plan.files.keySet().collect { relativePath(it) }.join(', ')}; " +
                         "not stubbed: ${missing.collect { it.path }.join(', ')}). The command will be executed normally."
            log.warning msg
            println msg
        }
        else {
            log.info "No stub files for outputs $outputs of stage $stageName"
        }
        return null
    }

    /**
     * Add index files for each of the files in the plan (including files matched by
     * wildcard outputs). An index that is itself an output of the command (declared, or
     * matched by a wildcard) is already part of the plan, and is not added again.
     */
    @CompileStatic
    private static void addIndexes(StubPlan plan) {
        Map<String,List<String>> indexExts = getIndexExtensions()
        plan.files.each { String canonical, String stubPath ->
            LinkedHashMap<String,String> indexes = findStubIndexes(canonical, new File(stubPath), indexExts)
            indexes.keySet().removeAll(plan.files.keySet())
            if(indexes) {
                log.info "Stub index files for $canonical: ${indexes.values()}"
                plan.indexes[canonical] = indexes
            }
        }
    }

    /**
     * Stubbing a wildcard output copies the stub files that match it, but it cannot remove
     * files from an earlier run that also match it (deleting the user's files is not something
     * we want to do implicitly). Those will still be picked up as outputs of the stage, mixed in
     * with the stub files, so the user is warned about them.
     */
    @CompileStatic
    private static void warnLeftoverGlobMatches(String stageName, StubPlan plan, List<GlobPipelineFile> globs) {
        for(GlobPipelineFile glob in globs) {
            List<String> leftovers = listGlobMatches(glob, globDir(glob))
                .collect { File f -> f.path }
                .grep { String path -> !plan.files.containsKey(path) }
            if(leftovers) {
                String msg = "WARNING: stage $stageName is stubbing wildcard output ${glob.path}, but existing files " +
                             "${leftovers.collect { relativePath(it) ?: it }.join(', ')} also match it and are not stubbed. " +
                             "They will be treated as outputs of the stage along with the stub files."
                log.warning msg
                println msg
            }
        }
    }

    /**
     * Find the stub counterpart of the given output.
     *
     * @return  an entry of stub directory => stub file, or null if the output
     *          is not stubbed, or cannot be stubbed (non-local storage, globs, or
     *          paths outside the run directory)
     */
    @CompileStatic
    static Map.Entry<String,File> findStub(PipelineFile output) {

        if(output.storage != null && !(output.storage instanceof LocalFileSystemStorageLayer)) {
            log.info "Output $output is not on local storage: stubbing not supported"
            return null
        }

        // Wildcard outputs have no single stub counterpart: see findStubGlob
        if(output instanceof GlobPipelineFile || output.path.contains('*'))
            return null

        String relative = relativePath(canonicalPath(output))
        if(relative == null) {
            log.info "Output $output is outside the run directory: stubbing not supported"
            return null
        }

        for(String dir in getStubDirs()) {
            File stubbed = new File(dir, relative)
            if(stubbed.exists())
                return new AbstractMap.SimpleImmutableEntry<String,File>(dir, stubbed)
        }
        return null
    }

    /**
     * Find the stub files matching a wildcard output.
     * <p>
     * The wildcard is only ever in the file name part of the output (the directory is
     * literal: see {@link GlobPipelineFile}), so the stub matches are the files in the
     * stub directory counterpart of that directory whose names match. The first stub
     * directory that has <i>any</i> match supplies all of them: matches are not merged across
     * stub directories, so that a higher priority directory can present a smaller set of
     * files than a lower priority one.
     *
     * @return  an entry of stub directory => stub files matching the wildcard (sorted by
     *          name), or null if no stub directory has a match, or the output cannot be
     *          stubbed (non-local storage, or outside the run directory)
     */
    @CompileStatic
    static Map.Entry<String,List<File>> findStubGlob(GlobPipelineFile output) {

        if(output.storage != null && !(output.storage instanceof LocalFileSystemStorageLayer)) {
            log.info "Output $output is not on local storage: stubbing not supported"
            return null
        }

        String relativeDir = relativePath(globDir(output).path)
        if(relativeDir == null) {
            log.info "Wildcard output $output is outside the run directory: stubbing not supported"
            return null
        }

        for(String dir in getStubDirs()) {
            List<File> matches = listGlobMatches(output, new File(dir, relativeDir))
            if(matches) {
                log.info "Wildcard output $output matched stub files $matches in $dir"
                return new AbstractMap.SimpleImmutableEntry<String,List<File>>(dir, matches)
            }
        }
        return null
    }

    /**
     * @return  the canonical directory that a wildcard output's matches are in
     */
    @CompileStatic
    static File globDir(GlobPipelineFile output) {
        File parent = new File(output.path).parentFile
        Utils.canonicalFileFor(parent == null ? '.' : parent.path)
    }

    /**
     * List the files in the given directory that match the file name part of the wildcard output.
     * Regex outputs (<code>produce(~"x.*")</code>) are matched as regular expressions, the
     * same way as {@link FileGlobber} matches them, others as file system globs.
     * <p>
     * Note: unlike {@link GlobPipelineFile#toPaths}, this does not create the directory, as it
     * is used to look in stub directories, which should never be modified.
     *
     * @return  matching files, sorted by name (empty if the directory does not exist)
     */
    @CompileStatic
    static List<File> listGlobMatches(GlobPipelineFile output, File dir) {
        File[] files = dir.listFiles()
        if(files == null)
            return []

        String namePattern = new File(output.path).name
        Closure<Boolean> matches
        if(output.pattern != null) {
            Pattern regex = Pattern.compile(namePattern)
            matches = { File f -> regex.matcher(f.name).matches() }
        }
        else {
            PathMatcher matcher = FileSystems.getDefault().getPathMatcher('glob:' + namePattern)
            matches = { File f -> matcher.matches(Paths.get(f.name)) }
        }
        return files.findAll { File f -> matches(f) }.sort { File f -> f.name }
    }

    /**
     * Determine which of a command's outputs must be regenerated because of stubbing, given
     * the meta data recorded when they were last created. This applies whether or not
     * stubbing is active in this run, so that:
     *
     * <li>outputs copied from stub files are regenerated in a run that does not
     *     stub them from the same directory (dummy data never leaks into a real run)
     * <li>with stubbing active, if <i>all</i> of the command's outputs have stub counterparts,
     *     an output that did not come from its stub file, or whose stub file has since
     *     been modified, is replaced. When only some outputs are stubbed the command runs
     *     for real (see {@link #plan}), so real outputs are left alone: otherwise the command
     *     would be re-executed on every run.
     * <p>
     * Wildcard outputs are expanded into the files they concern: the counterparts of their stub
     * matches (see {@link #findStubGlob}) and their existing local matches. When the wildcard
     * is stubbed, a local match with no stub counterpart is left alone, since stubbing could
     * not replace it anyway.
     *
     * @param outputs   the outputs of a single command
     * @param props     closure returning the meta data for an output, or null if there is none
     *
     * @return the outputs that are out of date (for wildcard outputs, the concrete files concerned)
     */
    @CompileStatic
    static List<PipelineFile> findOutOfDate(List<PipelineFile> outputs, Closure<OutputMetaData> props) {

        // Expand each output into the concrete files to check. A wildcard output contributes
        // the counterparts of its stub matches (which may not exist yet), and any existing
        // local files that match it (which may have been stubbed by an earlier run)
        List<StubCheck> checks = []
        boolean allStubbed = isEnabled() && !outputs.isEmpty()
        for(PipelineFile output in outputs) {
            if(output instanceof GlobPipelineFile) {
                GlobPipelineFile glob = (GlobPipelineFile)output
                File dir = globDir(glob)
                Map.Entry<String,List<File>> stubbed = isEnabled() ? findStubGlob(glob) : null
                if(stubbed == null)
                    allStubbed = false

                Set<String> stubNames = new HashSet<String>()
                if(stubbed != null) {
                    for(File stubFile in stubbed.value) {
                        stubNames << stubFile.name
                        checks << new StubCheck(
                            output: globMatchFile(glob, new File(dir, stubFile.name)),
                            stubbed: new AbstractMap.SimpleImmutableEntry<String,File>(stubbed.key, stubFile))
                    }
                }

                for(File local in listGlobMatches(glob, dir)) {
                    if(!stubNames.contains(local.name))
                        checks << new StubCheck(output: globMatchFile(glob, local), leftover: stubbed != null)
                }
            }
            else {
                Map.Entry<String,File> stubbed = isEnabled() ? findStub(output) : null
                if(stubbed == null)
                    allStubbed = false
                checks << new StubCheck(output: output, stubbed: stubbed)
            }
        }

        return checks.grep { StubCheck check ->

            PipelineFile output = check.output
            String stagedFrom = props(output)?.stagedFrom
            Map.Entry<String,File> stubFile = check.stubbed

            // A local file matching a wildcard output that is stubbed in this run, but which has no
            // stub counterpart: stubbing cannot remove it (see warnLeftoverGlobMatches), so treating
            // it as out of date would just cause the command to be re-stubbed on every run
            if(allStubbed && check.leftover) {
                log.info "Output $output matches a stubbed wildcard output but has no stub counterpart: ignoring for stubbing"
                return false
            }

            if(!allStubbed || stubFile == null) {
                if(stagedFrom) {
                    log.info "Output $output was stubbed from $stagedFrom but is not stubbed in this run: out of date"
                    return true
                }
                return false
            }

            if(stagedFrom != stubFile.key) {
                log.info "Output $output has stub file $stubFile.value but was not created from it (stagedFrom=$stagedFrom): out of date"
                return true
            }

            if(output.exists() && stubFile.value.lastModified() > output.toPath().toFile().lastModified()) {
                log.info "Stub file $stubFile.value is newer than output $output: out of date"
                return true
            }

            return false
        }.collect { StubCheck check -> check.output }
    }

    /**
     * @return  a pipeline file for a concrete file matched by a wildcard output, on the same storage.
     *          Stubbing only supports local storage, so that is assumed if none has been resolved.
     */
    @CompileStatic
    private static PipelineFile globMatchFile(GlobPipelineFile glob, File file) {
        new PipelineFile(file.path, glob.storage ?: new LocalFileSystemStorageLayer())
    }

    /**
     * A concrete file checked by {@link #findOutOfDate}
     */
    @CompileStatic
    private static class StubCheck {

        PipelineFile output

        /**
         * Stub directory => stub file for the output, if it has one in this run
         */
        Map.Entry<String,File> stubbed

        /**
         * True if the output is an existing match of a wildcard output that is stubbed in
         * this run, but has no stub counterpart itself
         */
        boolean leftover = false
    }

    @CompileStatic
    static String canonicalPath(PipelineFile output) {
        Utils.canonicalFileFor(output.path).path
    }

    /**
     * @return the path relative to the run directory, or null if it is not inside the run directory
     */
    @CompileStatic
    static String relativePath(String canonicalPath) {
        Path runDir = Paths.get(Runner.canonicalRunDirectory)
        Path path = Paths.get(canonicalPath)
        if(!path.startsWith(runDir))
            return null
        return runDir.relativize(path).toString()
    }
}
