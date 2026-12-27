/*
 * Copyright (c) 2014 MCRI, authors
 *
 * Permission is hereby granted, free of charge, to any person
 * obtaining a copy of this software and associated documentation
 * files (the "Software"), to deal in the Software without
 * restriction, including without limitation the rights to use,
 * copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the
 * Software is furnished to do so, subject to the following
 * conditions:
 *
 * The above copyright notice and this permission notice shall be
 * included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
 * EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES
 * OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
 * NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT
 * HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
 * WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
 * FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR
 * THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package bpipe

import groovy.transform.CompileStatic
import groovy.util.logging.Log;
import java.util.regex.Pattern

@Log
class Checker {
    
    // Directory in which checks will be stored (archive-aware, so read-only
    // commands can read checks from an extracted archive)
    static File getCheckDir() {
        File dir = BpipeArchive.resolve(".bpipe/checks")
        if(!dir.exists())
            dir.mkdirs()
        return dir
    }
    
    Closure checkClosure
    
    Check check = null
    
    PipelineContext ctx
    
    String name
    
    boolean executed = false

    public Checker(PipelineContext ctx, Closure check) {
        this.checkClosure = check
        this.ctx = ctx
    }
    
    public Checker(PipelineContext ctx, String name, Closure check) {
        this.checkClosure = check
        this.ctx = ctx
        this.name = name
    }
    
    private static Pattern EXCLUDED_CHECK_NAME_STAGES = ~'_.*inputs$'
    
    /**
     * Looks if a check is up to date with inputs or not, and if not, executes the check.
     * If it fails, the otherwise clause of the check construct is executed.
     * 
     * @param otherwiseClause
     */
    void otherwise(Closure otherwiseClause) {
        
        log.info("Evaluating Check $ctx.stageName / $name")

        this.executed = true

        if(Config.config.skipChecks) {
            log.info "Skipping check $ctx.stageName / $name (--no-checks mode)"
            return
        }

        Check check = getCheck()
        
        log.info "Check name = $check.name"
        
        check.pguid = Config.config.pguid
        check.script = Config.config.script
        
        def pipeline = Pipeline.currentRuntimePipeline.get()
        boolean applyName = this.ctx.applyName
        boolean nameApplied = pipeline.nameApplied
        List<PipelineFile> outputs 
        try {
            outputs = runCheckClosure(true)
        }
        finally {
            this.ctx.applyName = applyName
            pipeline.nameApplied = nameApplied
        }

        List inputs = Utils.box(ctx.@input) + ctx.resolvedInputs
        if(!inputs.isEmpty() && check.isUpToDate(inputs, outputs)) { // If inputs were referenced, use those to determine if check is up to date
            log.info "Check ${check.toString()} was already executed and is up to date with inputs $inputs"
            log.info "Cached result of ${check} was Passed: ${check.passed} Overridden: ${check.override}"
        }
        else
        if(ctx.executedOutputs.isEmpty() && check.isUpToDate(inputs,outputs)) { // No inputs? then we execute the check only IF a command ran
            log.info "Check ${check.toString()} was already executed and there are no inputs, and the stage did not execute any commands"
        }
        else {
            log.info "Check ${check.toString()} was not already executed or not up to date with inputs $inputs"
            this.executeCheck(check,outputs)
        }
            
        // Execute result of check
        if(!check.passed && !check.override) {
            ctx.currentCheck = check
            try {
              ctx.currentCheck.autoSave = true
              otherwiseClause()
            }
            finally {
                ctx.currentCheck.autoSave = false
                ctx.currentCheck = null
            }
        }
    }
    
    /**
     * Execute the given check, saving its results in the check's corresponding file
     * 
     * @param check     the Check to execute
     */
    @CompileStatic
    void executeCheck(Check check, List<PipelineFile> outputs) {
        
        PipelineStage pipelineStage = ctx.getCurrentStage()

        // The Check may have been loaded from a previous execution, carrying the
        // message set by that run's otherwise clause (fail / succeed / send).
        // That message describes the old result, not this one: if the check now
        // passes it must not keep reporting the old failure, and if it fails again
        // the otherwise clause will set a fresh message.
        check.message = null

        try { // Check either had not executed, or was not up-to-date

            EventManager.theInstance.signal(PipelineEvent.CHECK_EXECUTED, 
                 "Executing check $check.name", 
                 check.getEventDetails(pipelineStage))
  
            runCheckClosure(ctx.probeMode)
            
            check.passed = true
            check.state = 'pass'
            
            EventManager.theInstance.signal(PipelineEvent.CHECK_SUCCEEDED, 
                "Check ${check.name? /'$check.name'/:''} for stage $pipelineStage.displayName passed", 
                check.getEventDetails(pipelineStage)
            ) 
            
            if(!Runner.testMode && !ctx.probeMode) {
                check.save()
            }
        }
        catch(CommandFailedException e) {
            log.info "Check $check was executed and failed ($e)"
            check.passed = false
            check.state = 'review'
            check.save()
            
            EventManager.theInstance.signal(PipelineEvent.CHECK_FAILED, 
                "Check ${check.name? /'$check.name'/:''} for stage $pipelineStage.displayName failed", 
                check.getEventDetails(pipelineStage)
            )             
            
            if(outputs.any { !it.exists() })
                throw new PipelineError(
                  """

                  Check '$name' in stage $ctx.stageName failed, and also failed to create one or more required outputs:

                  ${outputs.join(", ")}

                  Due to the missing output, the otherwise clause was not executed and the pipeline was aborted.
                  """.stripIndent(), ctx
                )
        }
        catch(PipelineTestAbort e) {
            throw e
        }
        catch(PipelineDevRetry e) {
            throw e
        }
        catch(Exception e) {
            log.info "Check failed with non-command exception ($e)"
            e.printStackTrace()
            throw e
        }
    }
    
    /**
     * Run the closure for the check, returning any outputs that were inferred
     * <p>
     * Note: the closure throws an exception if the check fails. If no exception
     * is thrown, the check passed.
     */
    @CompileStatic
    List<PipelineFile> runCheckClosure(boolean probeMode) {
        
        check.executed = new Date()
            
        File checkFile = check.getFile(check.stage, check.name, check.branchHash)
        log.info "Executing check: $check with status in file: $checkFile"
        
        List oldOutputs = ctx.@output
        ctx.internalOutputs = ctx.resolvePipelineFiles([checkFile.path])
        ctx.internalInputs = Utils.box(ctx.@output)*.toString()
        boolean oldProbeMode = this.ctx.probeMode
        this.ctx.probeMode = probeMode
        List<String> previousOutputs = (List<String>)ctx.allInferredOutputs.collect()
        try {
            checkClosure()
        }
        finally {
            // A check can modify the outputs even if it doesn't reference any
            // Make sure it doesn't affect what gets passed on to next stage
            ctx.setRawOutput(oldOutputs)
            ctx.internalOutputs = []
            ctx.internalInputs = []
            ctx.probeMode = oldProbeMode
        }
        return ctx.resolvePipelineFiles(ctx.allInferredOutputs - previousOutputs)
    }
    
    /**
     * Look for a saved execution of this check, and if there is one, return it
     * If there is no saved check, create a new, unsaved one.
     * 
     * @return  a Check object representing the context, branch and stage being checked.
     */
    Check getCheck() {
        if(isLegacyCheck(ctx.stageName, ctx.branch.toString())) {
            check = Check.getCheck(ctx.stageName, this.name, ctx.branch.toString())
        }
        else {
            Pipeline pipeline = Pipeline.currentRuntimePipeline.get()
            
            String stagePath = ctx.pipelineStages.grep { 
                it.stageName && it.stageName != "Unknown" && !it.stageName.matches(EXCLUDED_CHECK_NAME_STAGES) 
            }*.stageName.join("_")
            
            String branchPath = pipeline.branchPath.join("_") + '_' + stagePath
            if(branchPath.size() > 60) {
                branchPath = Utils.sha1(branchPath) + "_" + ctx.branch.toString()
            }
            log.info "Computing check based on branchPath $branchPath"
            check = Check.getCheck(ctx.stageName, this.name, branchPath);
            check.branch = pipeline.branchPath.grep { it != 'all' }.reverse().join('/')
            return check
        }
    }
    
    /**
     * Legacy checks were saved with only the branch name, rather than full branch path.
     * 
     * @param   stageName
     * @param   branch
     * @return  true iif a saved, legacy check exists the given stage name and branch.
     */
    boolean isLegacyCheck(String stageName, String branch) {
        return Check.getFile(ctx.stageName, this.name, ctx.branch.toString()).exists()
    }
    
}
