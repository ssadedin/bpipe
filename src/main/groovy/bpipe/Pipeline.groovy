/*
 * Copyright (c) 2012 MCRI, authors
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

import groovy.json.JsonOutput;
import groovy.text.GStringTemplateEngine;
import groovy.text.GStringTemplateEngine.GStringTemplate;
import groovy.time.TimeCategory
import groovy.transform.CompileStatic

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Method
import java.nio.file.Files;
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger;

import groovy.util.logging.Log;
import groovy.xml.MarkupBuilder;
import groovy.transform.CompileStatic;

import java.util.logging.Level;
import java.util.logging.Logger
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream

import org.codehaus.groovy.reflection.CachedMethod;
import org.codehaus.groovy.runtime.ReverseListIterator

import bpipe.cmd.GenerateDSLCommand
import bpipe.graph.Graph;
import bpipe.storage.StorageLayer
import bpipe.storage.UnknownStoragePipelineFile
import static org.fusesource.jansi.Ansi.*

import static bpipe.Utils.isContainer 
import static bpipe.Utils.unbox 

import static bpipe.Edge.*

/**
 * Utility to convert a Node structure to a Map structure (primarily, for export as Json)
 */
class NodeListCategory {
    static Map toMap(Node n) {
        return  n.children()?[name: n.name(), type: n.attributes().type, children: n.children()*.toMap()]:[name:n.name(), type: n.attributes().type]
    }
    static String toJson(Node n) {
        groovy.json.JsonOutput.toJson(n.toMap())
    }
}

class ClosureScript extends Script {
    Closure closure
    def run() {
        closure.resolveStrategy = Closure.DELEGATE_FIRST
        closure.delegate = this
        closure.call()
    }
}

/**
 * Main Pipeline class.  Used by client to start a pipeline
 * running by specifying initial inputs and setting up 
 * surrounding category to enable implicit pipeline stage functions.
 */
public class Pipeline implements ResourceRequestor {
    
    public final static Logger log = Logger.getLogger('bpipe.Pipeline')
    
    /**
     * Default imports added to the top of all files executed by Bpipe
     */
    public static final String PIPELINE_IMPORTS = "import static Bpipe.*; import static bpipe.PipelineChannel.*; import static bpipe.RegionSet.bed; import static bpipe.Pipeline.filetype; import Preserve as preserve; import Intermediate as intermediate; import Accompanies as accompanies; import Produce as produce; import Transform as transform; import Filter as filter; import Concurrency as concurrency;"
    
    /**
     * The thread id of the master thread that is running the baseline root
     * pipeline
     */
    public static Long rootThreadId
    
    /**
     * The top level pipeline at the root of the pipeline hierarchy
     */
    public static Pipeline rootPipeline
    
    /**
     * A map of script file names to internal Groovy class names. This is needed
     * because Bpipe loads and evaluates pipeline scripts itself, which results in
     * scripts being assigned random identifiers. When such identifiers appear
     * in error messages it is confusing for users since they can't tell which
     * actual file th error occurred in (or which line). This map is populated
     * as each script is loaded by code that is prepended to each script file
     * by Bpipe on the first line.
     */
    public static Map<String,String> scriptNames = Collections.synchronizedMap([:])
    
    /**
     * Index of pipeline stage nodes, keyed of the closure that implements the stage
     */
    static Map<Closure, Node>   stageNodeIndex = Collections.synchronizedMap([:])
    
    /**
     * Global binding - variables and functions (including pipeline stages)
     * that are available to all pipeline stages.  Don't put
     * variables that are specific to a pipeline in here (even though this
     * is an instance method) because they are injected in a way that makes
     * them appear across all pipeline instances.  For pipeline instance 
     * specific variables, see {@link #variables}
     */
    Binding externalBinding = new Binding()
    
    /**
     * Variables that are only available to this specific instance of a 
     * running pipeline.
     */
    Map<String,String> variables = [:]
    
   
    /**
     * File name mappings belonging to this pipeline instance
     */
    Aliases aliases = new Aliases()
    
    /**
     * Id of thread that is running this pipeline
     */
    Long threadId
    
    /**
     * List of past stages that have already produced outputs.  This 
     * list is built up progressively as pipeline stages execute.
     */
    List<PipelineStage> stages = []
    
    /**
     * List of pipeline stages executed by *this* pipeline
     */
    List<PipelineStage> myStages = []
    
    /**
     * A list of "dummy" stages that are actually used to link other stages together
     */
    Set<Closure> joiners = Collections.newSetFromMap(new ConcurrentHashMap())
    
    /**
     * Files accumulated from channels in children of this pipeline
     */
    Map<String,List<PipelineFile>> channelResults = [:]
    
    /**
     * A node representing the graph structure of the pipeline underneath this 
     * pipeline
     */
    Node node = new Node(null, "root", [type:"pipeline"])
    
    /**
     * If this pipeline was spawned as a child of another pipeline, then
     * the parent is set to that pipeline
     */
    Pipeline parent = null
    
    /**
     * The number of children that have been forked from this parent
     */
    int childCount = 0
    
    /**
     * The index of this child in the children of its parent
     */
    int childIndex = -1
    
    String id = "0"
    
    /**
     * Metadata about the branch within which this pipeline is running. 
     * The primary meta data is a name for the pipeline that is added to 
     * output file names when the pipeline is run as a child pipeline.
     * This is null and not used in the default, root pipeline
     */
    Branch branch = new Branch()
    
    /**
     * The channel to which the pipeline belongs
     */
    String channel
    
    /**
     * If there are unmerged child branches pending for this branch, then they are set here
     */
    List<Branch> inboundBranches
    
    /**
     * Date / time when this pipeline started running
     * Only populated for main / root level pipeline instance
     */
    Date startDate 
    
    /**
     * Date / time when this pipeline finished running
     * Only populated for main / root level pipeline instance
     */
    Date finishDate 
    
    boolean isIdle = false
    
    boolean isBidding() {
        return !isIdle;
    }
    
    void setBranch(Branch value) {
        this.branch = value
        if(this.parent) {
            this.branch.setParent(this.parent.branch)
        }
    }
    
    /**
     * Whether the name for the pipeline has been applied in the naming of
     * files that are produced by the pipeline.  A pipeline segment with a 
     * name should only inject its name into the output file name sequence
     * once, so this flag is set true when that happens.
     */
    boolean nameApplied = false
    
    void setNameApplied(boolean value) {
        this.nameApplied = value
    }
    
    /**
     * Flag that is set to true if this pipeline has executed and experienced 
     * a failure
     */
    boolean failed = false
    
    /**
     * Set to true if the user aborted this branch using 'succeed'
     */
    boolean aborted = false
    
    /**
     * Set to true for child pipelines when they are terminated
     */
    boolean finished = false
    
    /**
     * If a pipeline failed with an exception, it sets the exception(s) here
     */
    List<Throwable> failExceptions = Collections.synchronizedList([])
    
    /**
     * If a pipeline fails but not with an exception, the reason, if known
     * is set here
     */
    String failReason
    
    /**
     * The base context from which all others are generated
     */
    PipelineContext rootContext
    
    /**
     * Due to certain constraints in how Groovy handles operator 
     * overloading and injections of methods into classes at runtime,
     * we can only add certain methods in a static context.  To handle that,
     * we have a global (non-thread-safe) "current" pipeline.
     * <p>
     * To access the pipeline, use the #withCurrentUnderConstructionPipeline method
     * which will synchronize on the variable so that we can guarantee that no two
     * are accessed at the same time.
     */
    static Pipeline currentUnderConstructionPipeline = null
    
    /**
     * In a situation where multiple parallel exeuction paths are
     * running there are child pipelines. The child stages
     * inside the child pipeline are associated with the pipeline 
     * by this thread local variable
     */
    public static ThreadLocal<Pipeline> currentRuntimePipeline = new ThreadLocal()
    
    
    /**
     * Documentation about this pipeline
     */
    static Map<String,Object> documentation = [:]
    
    /**
     * Create a pipeline, initialized with all the already discovered
     * segment-joining closures
     */
    Pipeline() {
        this.joiners = segmentJoiners.clone()
    }
    
    String getName() {
        return branch?.name?:""
    }
    
    /**
     * Allow user to add arbitrary documentation about their pipeline
     */
    static about(Map<String,Object> docs) {
        documentation += docs
    }
    
    static title(String theTitle) {
        about(title:theTitle)
    }
    
    static name(String theName) {
        about(name:theName)
    }
    
    static version(Object version) {
        about(version:version)   
    }
    
    /**
     * Inputs that are declared as required by the user
     */
    static Map requiredInputs = [:]
    
    /**
     * Declare the given inputs as required
     */
    static inputs(Map<String,Object> requiredInputs) {
        // Check that the given inputs are provided, or throw an error
        Pipeline.requiredInputs += requiredInputs
    }
    
    /**
     * The current context of the pipeline executing in this thread,
     * or null if there is no context.
     */
   static ThreadLocal<PipelineContext> currentContext = new ThreadLocal()
    
    static requires(Map<String,Object> requiredInputs) {
        
        if(currentContext.get()) { // called from within pipeline stage
            currentContext.get().requires(requiredInputs)
        }
        else {
            requiredInputs.each { k, v ->
                if(!Runner.binding.variables.containsKey(k)) {
                    throw new ValueMissingError(
                    """
                    Variable or parameter '$k' was not specified but is required to run this pipeline.
    
                    You can specify it in the following ways:
    
                               1. define the variable in your pipeline script: $k="<value>"
                               2. provide it from the command line by adding a flag:  -p $k=<value>
    
                    The parameter $k is described as follows:
    
                                   $v
                    """.stripIndent().trim()) 
                }
            }
        }
    }
    
    void checkRequiredInputs(def providedInputs) {
        requiredInputs.each { key, details ->
            log.info "Checking if input matching $key is provided in $providedInputs"
            if(!providedInputs.any { key.equals(file(it).name) || it.endsWith('.' + key)}) {
                throw new InputMissingError(key,details)
            }
            else
                log.info "Input type $key provided"
        }
    }
    
    /*
    static void var(String value, String description) {
        if(!this.localVariables.containsKey(value) && !this.extraBinding.variables.containsKey(value)) {
            log.info "Using default value of variable $k = $v"
            this.localVariables[value] = new UnknownRequiredValue(description:description)
        }
    }
    */
    
    /**
     * Due to certain constraints in how Groovy handles operator 
     * overloading and injections of methods into classes at runtime,
     * we can only add certain methods in a static context.  To handle that,
     * we have a global (non-thread-safe) "current" pipeline.  Fortunately this 
     * is only needed during the pipeline definition stage and not during 
     * execution, so in fact we can afford to be single threaded in how
     * we access this pipeline and only one pipeline is ever under construction
     * at a time (even if multiple pipelines are constructed).
     * 
     * @param c
     * @return
     */
    static Pipeline withCurrentUnderConstructionPipeline(Pipeline p, Closure c) {
        synchronized(Pipeline.class) {
            currentUnderConstructionPipeline = p
            c(currentUnderConstructionPipeline)    
            currentUnderConstructionPipeline = null
        }
    }
    
    /**
     * Creates a set of Chr objects based on regions supplied by the arguments
     * which can be string values ('X','Y'), integers (1,3,4) or ranges (1..3),
     * or optionally a Map which is treated as a configuration object and passed
     * through to the created Chr objects. Map values can be passed as individual
     * map entries (groovy named arguments), or the whole map can be passed as a literal
     * object, in which case it must be the first argument.
     * <p>
     * In practice this is used for parallezing pipelines based on chromosome.
     * See {@link PipelineCategory#multiply(java.util.Set, java.util.List)}
     */
    //    @CompileStatic - causes compile error with gradle, groovy 3.0.10
    static Set<Chr> chr(Object... objs) {
        
        // Default configuration
        def cfg = [ filterInputs: "auto" ]
        
        // If a configuration is passed then override the default config with that
        // Note: the Map will always be first because Groovy enforces that
        if(objs && objs[0] instanceof Map) {
            cfg += (Map)objs[0]
            objs = objs[1..-1]
        }
        
        if(!objs) 
            throw new PipelineError("Attempt to parallelize by chromosome is missing required argument for which chromosomes to parallelize over")
            
        Set<Chr> result = [] as Set
        for(Object o in objs) {
            
            if(o instanceof Closure) 
                o = o()
            
            if(o instanceof Range || o instanceof List || o instanceof Set) {
                for(r in o) {
                    result << new Chr(addPrefix(String.valueOf(r)), cfg)
                }
            }
            else 
            if(o instanceof String || o instanceof Integer) {
                result << new Chr(addPrefix(String.valueOf(o)), cfg)
            }
        }
        
        // If a region was specified on the command line or in config, 
        // check for overlap
        if(Config.region) {
            if(result.any { it.name == Config.region.value }) {
                log.info "Overriding pipeline regions with region specified on command line: ${Config.region}"
                result.clear()
                result.add(new Chr(Config.region.value, cfg))
            }
            else {
                println "WARNING: region specified on command line or configuration (${Config.region})  does not overlap regions specified in pipeline: $objs"
                println "WARNING: region will be ignored for this portion of the pipeline"
            }
        }
        
        return result
    }
    
    @CompileStatic
    static String addPrefix(String chr) {
        if(chr.startsWith(defaultGenomeChrPrefix))
            return chr
        else
            return defaultGenomeChrPrefix + chr
    }
    
    /**
     * Define a pipeline segment - allows a pipeline segment to
     * be created and stored in a variable
     */
    static def segment(Closure pipelineBuilder) {
        
        Pipeline pipeline = new Pipeline()
        PipelineCategory.addStages(pipelineBuilder.binding)
        
        if(pipelineBuilder.binding != Runner.binding) {
            pipelineBuilder.binding.variables.putAll(Runner.binding.variables)
        }
        
        if(System.getenv("BPIPE_LIB")) {
            def pipeFolders = System.getenv("BPIPE_LIB").split(Utils.isWindows()?";":":").collect { new File(it) }
            GroovyShell shell = new GroovyShell(Runner.class.classLoader.rootLoader, pipelineBuilder.binding)
            loadExternalStagesFromPaths(shell, pipeFolders, true, true)        
        }

        Object result = pipeline.execute([], pipelineBuilder.binding, pipelineBuilder, false)
        
        segmentJoiners.addAll(pipeline.joiners)
        
        if(!(result in segmentBuilders))
            segmentBuilders[result] = pipelineBuilder
        
        return result
    }
    
    /**
     * A map from the generated closure for a segment to the closure that
     * built it. This allows us to know which builder was used for a closure when
     * it is encountered. It is used in the constructing the graph structure of the
     * pipeline which needs to understand which closures are segments and 
     * to invoke the builder to recreate the segment in graph form (see
     *  DefinePipelineCategory).
     */
    static Map<Closure,Closure> segmentBuilders = [:]
    
    static List<Closure> segmentJoiners = []
    
    /**
     * Default run method - introspects all the inputs from the binding of the
     * pipeline closure.
     */
    static def run(Closure pipeline) {
       run(pipeline.binding.variables.args, pipeline.binding, pipeline) 
    }
    
    static def run(Object host, Closure pipeline) {
        if((host instanceof String) || (host instanceof List)) {
            // When it is a string, interpret it as an input file
            run(host, pipeline.binding, pipeline) 
        }
        else
            run(pipeline.binding.variables.args, host, pipeline) 
    }
    
    /**
     * Launch a pipeline, possibly in one of the subsidiary modes (test, diagram, etc)
     * 
     * @param inputFile
     * @param host
     * @param pipelineBuilder
     */
    static def run(def inputFile, Object host, Closure pipelineBuilder) {
        
        if(Runner.codeReloadInProgress) {
            // Dev mode re-evaluates pipeline scripts the user has edited.  Reloading the
            // code of a stage must not cause the pipeline to be launched again.
            log.info "Ignoring call to run() while reloading pipeline code in dev mode"
            return null
        }

        if(sourceLoadInProgress) {
            // Files given with -s / --source are loaded only for their stage definitions;
            // the pipeline to run comes from the main script (or the command line, for
            // execute). Honouring a run statement here would launch a second pipeline and
            // leave the config locked for the real one.
            log.info "Ignoring call to run() in a script loaded via -s / --source"
            return null
        }

        if(Config.config.mode in ["run","retry","resume","remake"] && !Runner.testMode) { 
            ExecutorPool.startPools(ExecutorFactory.instance, Config.userConfig, false, true) 
        }  
        
       
        log.info("Running with INPUT " + inputFile)
        
        initResourceUnitMetaClass()
        
        Pipeline pipeline = new Pipeline()
        
        if(Config.region != null) {
            String regionValue = Config.region
            pipeline.branch.region = new RegionValue(regionValue)
        }
        else {
            pipeline.branch.region = new RegionValue("")
        }
        
        // To make life easier when a single argument is passed in,
        // debox it from the array so that pipeline stages that 
        // expect a single input do not unexpectedly get an array    
        inputFile = Utils.unbox(inputFile)
        
        if(host)
            PipelineCategory.addStages(host)
            
        if(!(host instanceof Binding))
            PipelineCategory.addStages(pipelineBuilder.binding)
            
        ToolDatabase.instance.setToolVariables(pipeline.externalBinding)
        
        // In dev mode, config must remain mutable so it can be reloaded when
        // config files are modified during dev interaction
        if(!Runner.devMode && !Config.config.devAt)
            Config.lockUserConfig()
        
        NotificationManager.instance.setChannelVariables(pipeline.externalBinding)
        
        pipeline.loadExternalStages()
        pipeline.joiners += segmentJoiners
        
        Runner.running = true

        def mode = Config.config.mode 

        // Report mistakes in secrets configuration (eg: a stage requiring a secret that is
        // not defined) before anything runs, rather than when the stage is reached
        if(mode in ["run","resume"]) {
            try {
                bpipe.secrets.SecretManager.instance.validateReferences(Config.userConfig)
            }
            catch(PipelineError e) {
                System.err.println("\nError in secrets configuration: " + e.message + "\n")
                Runner.exit(1)
            }
        }

        if(mode in ["run","documentation","register","resume"]) // todo: documentation should be its own mode! but can't support that right now
            pipeline.execute(inputFile, host, pipelineBuilder)
        else
        if(mode in ["diagram","diagrameditor"])
            pipeline.renderMxGraph(pipeline.diagram(host, pipelineBuilder), Runner.opts.arguments()[0], mode == "diagrameditor")
        else
        if(mode in ["documentation"])
            pipeline.documentation(host, pipelineBuilder, Runner.opts.arguments()[0])
        else
        if(mode == "generate-dsl")
            pipeline.generateDSL(host, pipelineBuilder)
            
        return pipeline;    
    }

    /**
     * Set some magic properties on integers that let you (ab)use them
     * to create resource specifications, such as 1024.GB, etc.
     */
    private static void initResourceUnitMetaClass() {
        Integer.metaClass.getProperty = { String name ->
            Integer n = delegate
            if(name == "GB") {
                return new ResourceUnit(amount: n * 1024 as Integer, key: "memory")
            }
            else
            if(name == "MB") {
                return new ResourceUnit(amount: n as Integer, key: "memory")
            }
            else
                return new ResourceUnit(amount:n as Integer, key: name)
        }
    }
    
    /**
     * Set this branch to name the next output file as a merge of output files from 
     * the most recent parallel section. This supports implementation of the 
     * merge point operator (>>>).
     * 
     * @param currentStage
     */
    void setMergePoint(PipelineStage currentStage) {
        int lastStageIndex = stages.findLastIndexOf { it instanceof FlattenedPipelineStage }
        FlattenedPipelineStage lastStage = lastStageIndex>=0 ? stages[lastStageIndex] : null
        if(lastStage) {
            log.info "Mergepoint initiated for branches: " + lastStage.branches*.name + " at stage " + currentStage.stageName
            this.inboundBranches = lastStage.branches
        }
        else {
            log.warning "Can't merge branches: there was no previous parallel stage!"
            System.err.println "WARNING: A merge point was specified using >>> but no previous parallel stage to merge from was identified. The merge operator will be ignored."
        }
    }
    
    /**
     * Runs the specified closure in the context of this pipeline 
     * and both decrements and notifies the given counter when finished.
     */
    void runSegment(def inputs, Closure s) {
        Pipeline prevPipeline = currentRuntimePipeline.get()
        try {
            currentRuntimePipeline.set(this) 
        
            this.rootContext = createContext()
            
            this.threadId = Thread.currentThread().id
            
            PipelineStage currentStage = new PipelineStage(rootContext, s)
            currentStage.synthetic = true
            
            if(inputs && (inputs instanceof List) && inputs.size()>20) {
                log.info "Running segment with ${inputs.size()} inputs starting with ${inputs.take(10)} ..."
            }
            else
                log.info "Running segment with inputs $inputs"

            this.addStage(currentStage)
            
            List<PipelineFile> inputCopy = Utils.resolveToDefaultStorage(inputs)
            
            currentStage.context.@input = inputCopy
            currentStage.context.branchInputs = inputCopy
            
            String.metaClass.getPrefix = {
                PipelineCategory.getPrefix(delegate)
            }          
            
            try {
                currentStage.run()
                log.info "Pipeline segment ${this.branch} in thread ${Thread.currentThread().id} has finished normally"
            }
            catch(UserTerminateBranchException e) {
                log.info "Pipeline segment ${this.branch} has terminated by 'succeed' in user script: $e.message"
                
                println "${new Date()} MSG: Branch ${branch=='all'?'':branch} completed: $e.message"
                aborted = true
            }
            catch(PipelinePausedException e) {
                log.info "Pipeline segment ${this.branch} has terminated by user initiated pause"
                
                println "${new Date()} MSG: Branch ${branch=='all'?'':branch} aborted due to user initiated pause"
                aborted = true
            }
            catch(PipelineError e) {
                log.info "Pipeline segment in thread ${Thread.currentThread().id} failed (2): " + e.message
//                System.err << "Pipeline failed! (2) \n\n"+e.message << "\n\n"
                
                if(!e.summary) {
                    if(e.ctx && e.ctx.stageName != "Unknown")
                        System.println "\nERROR: stage $e.ctx.stageName failed: $e.message \n"
                    else
                        System.println "\nERROR: $e.message \n" 
                }
                        
                failed = true
                if(e instanceof PatternInputMissingError)
                    throw e
                failExceptions << e
            }
            catch(PipelineTestAbort e) {
                log.info "Pipeline segment aborted due to test mode"
                if(!e.summary)
                    println "\n\nAbort due to Test Mode!\n\n" + Utils.indent(e.message) 
                failReason = "Pipeline was run in test mode and was stopped before performing an action. See earlier messages for details."
                failed = true
            }
            catch(Error e) {
                // This is important to prevent the parent from allowing the pipeline to continue
                // in the face of things like OutOfMemoryError etc.
                failed = true 
                log.severe "Internal error in thread ${Thread.currentThread().id}: " + e.toString()
                System.err.println "Internal error: " + e.toString()
                throw e
            }
        }
        finally {
            log.info "Finished running segment in thread ${Thread.currentThread().id} for inputs $inputs"
            Concurrency.instance.unregisterResourceRequestor(this)
            
            if(currentRuntimePipeline.get() == this && !Runner.running) {
                currentRuntimePipeline.set(prevPipeline)
            }
        }
    }
    
    /**
     * The current pipeline build operation - if building the real pipeline,
     * it's PipelineCategory, but when the pipeline structure graph is being 
     * created, it's DefinePipelineCategory
     */
    static Class builderCategory = PipelineCategory
    

    /**
     * Construct the pipeline using the given pipelineBuilder closure, and then 
     * if the launch flag is true, launch it
     * 
     * @param inputFile
     * @param host
     * @param pipelineBuilder
     * @param launch
     * @return
     */
    private Closure execute(def inputFile, Object host, Closure pipelineBuilder, boolean launch=true) {
        
        List<String> inputFiles = Utils.box(inputFile)
        
        Pipeline previousRootPipeline = Pipeline.rootPipeline
        
        Pipeline.rootThreadId = Thread.currentThread().id
        this.threadId = Pipeline.rootThreadId
        Pipeline.rootPipeline = this
        
        try {
            // We have to manually add all the external variables to the outer pipeline stage
            initializeBindingWithExternalVariables(pipelineBuilder)
            
            initializeBindingWithGenomes(pipelineBuilder)
            
             // Add all the pipeline variables to the external binding
            this.externalBinding.variables += pipelineBuilder.binding.variables
            
            def cmdlog = CommandLog.cmdLog
            startDate = new Date()
            if(launch) {
                initializeRunLogs(inputFiles)
            }
            
            Map pipelineStructure = launch ? diagram(host, pipelineBuilder) : null
            
            def constructedPipeline = constructPipeline(pipelineBuilder)
            
            if(launch) {
                EventManager.instance.signal(PipelineEvent.STARTED, "Pipeline started", [pipeline:pipelineStructure])
                launchPipeline(constructedPipeline, inputFiles, startDate)
            }

            // Make sure the command log ends with newline
            // as output is not terminated with one by default
            cmdlog << ""
           
            return constructedPipeline
        }
        finally {
            if(!launch) {
                Pipeline.rootPipeline = previousRootPipeline
            }
        }
    }

    
    private Closure constructPipeline(Closure pipelineBody) {
        def constructedPipeline
        use(builderCategory) {
            // Build the actual pipeline
            Pipeline.withCurrentUnderConstructionPipeline(this) {
                constructedPipeline = pipelineBody()
                // See bug #60
                if(constructedPipeline instanceof List) {
                    currentRuntimePipeline.set(this)
                    constructedPipeline = (Closure)PipelineCategory.splitOnFiles("*", constructedPipeline, false)
                    currentRuntimePipeline.set(null)
                }
            }
        }
        return constructedPipeline
    }

    private void initializeBindingWithExternalVariables(Closure pipelineBody) {
        this.externalBinding.variables.each {
            log.info "Loaded external reference: $it.key"
            if(pipelineBody.binding.variables.containsKey(it.key))
                log.info "External reference $it.key is overridden by local reference"
            pipelineBody.binding.variables.put(it.key,it.value)
        }
    }

    private void initializeBindingWithGenomes(Closure pipelineBody) {
        Pipeline.genomes.each {
            log.info "Loaded genome reference: $it.key"
            if(!pipelineBody.binding.variables.containsKey(it.key))
                pipelineBody.binding.variables.put(it.key,it.value)
            else
                log.info "Genome $it.key is overridden by local reference"
        }
    }
    
    /**
     * Run the pipeline, handling any errors and printing out results to the
     * console.
     * 
     * @param constructedPipeline
     * @param inputFile
     */
    @CompileStatic
    void launchPipeline(Closure constructedPipeline, List<String> rawInputFiles, Date startDate) {
        
        CommandLog cmdlog = CommandLog.cmdLog
        
        String failureMessage = null
        try {
            
            this.checkRequiredInputs(rawInputFiles)
            
            if(rawInputFiles && rawInputFiles.any { it.is(null) }) 
                throw new PipelineError("One or more input files provided to the run method was null. Please check the arguments")

            List<PipelineFile> resolvedInputFiles = StorageLayer.resolve(rawInputFiles)
            checkForMissingInputs(resolvedInputFiles)
            
            if(!Runner.opts['t']) {
                writeJobPIDFile()
                scheduleStatsUpdate()
            }
            
            if(!Config.userConfig.getOrDefault('allowGlobalWrites',false)) {
                Runner.binding.readOnly = true
            }
            
            if(Runner.runDelayMs > 0L) {
                println "\nMSG: Waiting ${Runner.runDelayMs}ms before starting ...\n"
                Thread.sleep(Runner.runDelayMs)
            }
            
            runSegment(resolvedInputFiles, constructedPipeline)
                    
            if(failed) {
                failureMessage = summarizeExceptions(failExceptions)
            }
        }
        catch(PatternInputMissingError e) {
            clearMissingFilePromptText()
        }
        catch(InputMissingError e) {
            failureMessage = """
                A required input was missing from the files given as input.
                        
                         Input Type:  $e.inputType
                        Description:  $e.description""".stripIndent()
            failed = true
        }
        catch(PipelineError e) {
            failed = true
            failExceptions << e
            failureMessage = e.getMessage()
        }
        catch(Exception e) {
            log.throwing "Pipeline", "Unexpected failure", e
            failed = true
            throw e
        }
                
        finishDate = new Date()
        
        printCompletionMessages(failureMessage, cmdlog, startDate)
               
        // See if any checks failed
        List<Check> allChecks = Check.loadAll()
        List<Check> failedChecks = allChecks.grep { Check c -> !c.passed && !c.override }
        if(failedChecks) {
            println "\nWARNING: ${failedChecks.size()} check(s) failed. Use 'bpipe checks' to see details.\n"
        }
        
        sendFinishedEvent(startDate, allChecks)
        
        if(!Runner.opts['t'])
            saveResultState(failed, allChecks, failedChecks) 
        
        if(!failed) {
            summarizeOutputs(stages)
        }
        
        // Ensure any buffered metadata writes are persisted before the process exits
        // (critical for the async SQLite backend where the daemon flush thread may be
        // killed by JVM shutdown before draining the queue)
        Dependencies.instance.store.flush()
    }
    
    @CompileStatic
    String summarizeExceptions(List<Throwable> failExceptions) {
        return '\n' + failExceptions.collect { e ->
            if(e instanceof PipelineError && ((PipelineError)e).ctx) {
                PipelineError pe = (PipelineError)e
                String branchPart = pe.ctx?.branch?.firstNonTrivialName ? " ($pe.ctx.branch.firstNonTrivialName) " : ""
                String stageName = pe.ctx?.stageName
                if(stageName && stageName != "Unknown") {
                    String mainMessage = "In stage ${pe.ctx?.stageName}$branchPart: " + pe.message
                    
                    if(pe instanceof CommandFailedException) {
                        OutputLog o = pe.getCommand().outputLog
                        if(o?.getLastTailLines()) {
                            mainMessage += "\n\nTrailing lines:${ansi().fgRed()}\n\n    " + o.getLastTailLines().join('\n    ')  + ansi().fgDefault() + '\n'
                        }
                        else {
                            mainMessage += "\nNo output recorded from command\n"
                        }
                    }
                    
                    return mainMessage
                }
                else {
                    return pe.message
                }
            }
            else {
                return e.message
            }
        }.join('\n')
    }
    
    private void clearMissingFilePromptText() {
        new File(".bpipe/prompt_input_files." + Config.config.pid).text = ''
    }

    private void printCompletionMessages(String failureMessage, CommandLog cmdlog, Date startDate) {
        if(Runner.testMode && failed && failExceptions.empty) {
            println("\n"+" Pipeline Test Succeeded ".center(Config.config.columns,"="))
        }
        else {
            println("\n"+" Pipeline ${failed?'Failed':'Succeeded'} ".center(Config.config.columns,"="))
        }

        if(failed) {
            println failureMessage
            if(!Runner.testMode) {
                println "\nUse 'bpipe errors' to see output from failed commands.\n"
            }
        }

        if(rootContext)
            rootContext.msg "Finished at " + finishDate
        else
            println "Finished at " + finishDate

        about(finishedAt: finishDate)
        cmdlog << "# " + (" Finished at " + finishDate + " Duration = " + TimeCategory.minus(finishDate,startDate) +" ").center(Config.config.columns,"#")
        

    }

    /**
     * Send the event signalling that the pipeline has completed
     */
    private void sendFinishedEvent(Date startDate, List allChecks) {
        log.info "Sending FINISHED event for $startDate - $finishDate"

        EventManager.instance.signal(PipelineEvent.FINISHED, "Pipeline " + (failed?"Failed":"Succeeded"),
                [
                    pipeline:this,
                    checks:allChecks,
                    result:!failed,
                    startDate:startDate,
                    finishDate:finishDate,
                    commands: CommandManager.executedCommands
                ])
    }
    
    /**
     * If any of the input files could not be resolved to a storage system, throw an error.
     * 
     * @param files
     */
    @CompileStatic
    void checkForMissingInputs(List<PipelineFile> files) {
        List<PipelineFile> missing = files.grep { it instanceof UnknownStoragePipelineFile }
        if(!missing.isEmpty()) {
            throw new PipelineError("""
            One or more provided inputs could not be resolved to an existing file in any configured filesystem:

                ${missing.join('\n                ')}
            
            Please check if these files exist, and that you have configured your storage correctly, if these
            are non-local files.
            """.stripIndent())
        }
    }
    
    private writeJobPIDFile() {
        new File(".bpipe/run.pid").text = Config.config.pid
        File jobFile = new File(Runner.LOCAL_JOB_DIR, Config.config.pid)
        jobFile.append("-----------------------\npguid: " + Config.config.pguid+"\n")
    }
    
    private final static int STATS_POLLER_INTERVAL = 120000
    
    private scheduleStatsUpdate() {
        long intervalMs = Config.userConfig.getOrDefault('stats_update_interval', STATS_POLLER_INTERVAL)
        
        Poller.instance.executor.scheduleAtFixedRate({
            try {
                saveResultState(failed, [], [])
            }
            catch(Throwable t) {
                log.severe "Failed to save result state!"
            }
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS)
    }
    
    final static String DATE_FORMAT="yyyy-MM-dd HH:mm:ss"
    
    void saveResultState(boolean failed, List<Check> allChecks, List<Check> failedChecks) {
       
        long nowMs = System.currentTimeMillis()
        
        new File(".bpipe/results").mkdirs()
        
        // Compute the total runtime of all tools
        List<Command> commandList
        synchronized(CommandManager.executedCommands) {
          commandList = CommandManager.executedCommands.collect { it } // clone not supported natively
        }
        
        long commandTimeMs = commandList.sum {  Command cmd -> (cmd.stopTimeMs - cmd.startTimeMs) }
        if(commandTimeMs == null)
            commandTimeMs = 0
           
        File scriptFile = new File(Config.config.script).canonicalFile
                  
        new File(".bpipe/results/${Config.config.pid}.xml").withWriter { w ->
            MarkupBuilder xml = new MarkupBuilder(w)
            xml.job(id:Config.config.pid) {
                script(scriptFile.absolutePath)
                succeeded(String.valueOf(!failed))
                startDateTime(startDate.format(DATE_FORMAT))
                if(finishDate)
                    endDateTime(finishDate.format(DATE_FORMAT))
                totalCommandTimeSeconds(commandTimeMs/1000)
                
                commands {
                   commandList.each {  Command cmd ->
                        command {
                            id(cmd.id)
                            stage(cmd.name)
                            branch(cmd.branch?.name?:"")
                            def regionVal = cmd.branch?.properties?.region
                            if(regionVal instanceof RegionValue && !regionVal.isEmpty()) {
                                region {
                                    size(regionVal.totalSize)
                                    id(regionVal.id)
                                }
                            }
                            content(cmd.command)
                            start(new Date(cmd.startTimeMs).format(DATE_FORMAT))
                            end(new Date(cmd.stopTimeMs).format(DATE_FORMAT))
                            resources {
                                procs cmd.rawProcessedConfig?.procs
                                memory cmd.rawProcessedConfig?.memory
                            }
                            if(cmd.utilisation != null) {
                                def u = cmd.utilisation
                                Map utilAttrs = [:]
                                if(u.source) utilAttrs.source = u.source
                                if(u.capturedAtMs) utilAttrs.capturedAtMs = u.capturedAtMs
                                utilisation(utilAttrs) {
                                    if(u.elapsedSeconds != null) elapsedSeconds(u.elapsedSeconds)
                                    if(u.cpuSecondsTotal != null) cpuSecondsTotal(u.cpuSecondsTotal)
                                    if(u.coresUsed != null) coresUsed(u.coresUsed)
                                    if(u.maxRssBytes != null) maxRssBytes(u.maxRssBytes)
                                    if(u.maxVmemBytes != null) maxVmemBytes(u.maxVmemBytes)
                                    if(u.state) state(u.state)
                                    if(u.extras) {
                                        extras {
                                            u.extras.each { k, v ->
                                                extra(key: k, value: v)
                                            }
                                        }
                                    }
                                }
                            }
                            if(cmd.inputs) {
                                inputs {
                                    cmd.inputs.each { PipelineFile pf ->
                                        Map attrs = [path: pf.toString()]
                                        try {
                                            long sz = pf.length()
                                            if(sz > 0)
                                                attrs.bytes = sz
                                        }
                                        catch(Exception ignore) {
                                            // size unavailable (cloud path / missing / unsupported) — emit path only
                                        }
                                        input(attrs)
                                    }
                                }
                            }
                            exitCode(cmd.exitCode)
                        }
                   }
                }
            }
        }
        
        log.info "Saved pipeline state in ${System.currentTimeMillis() - nowMs}ms"
    }
    
    void initializeRunLogs(List<String> inputFiles) {
        def cmdlog = CommandLog.cmdLog
        cmdlog.write("")

        cmdlog << "#"*Config.config.columns 
        cmdlog << "# Starting pipeline at " + (new Date())
        cmdlog << "# Input files:  $inputFiles"
        cmdlog << "# Output Log:  " + Config.config.outputLogPath 
            
        printStartMessage(startDate)
            
        about(startedAt: startDate)
    }

    private static printStartMessage(Date startDate) {
        Calendar cal = Calendar.instance
        cal.time = startDate
        String startDateTime = cal.format("yyyy-MM-dd HH:mm") + " "

        OutputLog startLog = new OutputLog("----")
        startLog.bufferLine("╒" + "═"*(Config.config.columns-2) + '╕')
        
        if(documentation?.title) {
            startLog.bufferLine("|" + " " * (Config.config.columns-2) + "|")
            startLog.bufferLine("| " + documentation.title.center(Config.config.columns-3) + "|")
            startLog.bufferLine("|" + " " * (Config.config.columns-2) + "|")
            startLog.bufferLine("|" + " Starting at $startDateTime".center(Config.config.columns-2) + "|")
        }
        else {
            startLog.bufferLine("|" + " Starting Pipeline at $startDateTime".center(Config.config.columns-2) + "|")
        }
        startLog.bufferLine("╘" + "═"*(Config.config.columns-2) + '╛')
        startLog.flush()
    }
    
    PipelineContext createContext() {
       def ctx = new PipelineContext(this.externalBinding, this.stages, this.joiners, this.branch) 
        if(branch.properties.containsKey("dir")) {
            ctx.outputDirectory = branch.dir
        }
        else
            ctx.outputDirectory = Config.config.defaultOutputDirectory
       return ctx
    }
    
    /**
     * Create an artificial stage that supplies inputs to this pipeline as if they were outputs
     * of a previous set of stages joined to this pipeline's stages.
     */
    PipelineStage createDummyStage(List files) {
        PipelineContext dummyPriorContext = this.createContext()
        PipelineStage dummyPriorStage = new PipelineStage(dummyPriorContext,{})

        // Need to set this without redirection to the output folder because otherwise
        dummyPriorContext.setRawOutput(files)
        dummyPriorContext.@input = files.collect {
            it instanceof PipelineFile ? it : new UnknownStoragePipelineFile(it)
        }
        
        long threadId = Thread.currentThread().id

        log.info "Created dummy prior stage for thread ${threadId} with outputs : ${dummyPriorContext.@output}"
        return dummyPriorStage
    }
    
    List<Pipeline> children = []
    
    /**
     * Create a new pipeline that is initialized with copies of all the same state
     * that this pipeline has.  The new pipeline can execute concurrently with this
     * one without interfering with this one's state.
     * <p>
     * If the fork is created in the context of a PipelineChannel then inputs
     * from channel will be prioritised over inputs from other branches.
     * 
     * Note:  the new pipeline is not run by this method; instead you have to
     *        call one of the {@link #run(Closure)} methods on the returned pipeline
     */
    @CompileStatic
    Pipeline fork(Node branchPoint, String childName, String id, PipelineChannel pipelineChannel) {
        
//        assert branchPoint in this.node.children()
        
        Pipeline p = new Pipeline()
        p.node = new Node(branchPoint, childName, [type:'pipeline',pipeline:p])
        p.joiners =  this.joiners
        p.aliases = this.aliases
        p.parent = this
        p.childIndex = this.childCount
        p.branch.@pipelineChannel = pipelineChannel
        
        if(id == null) 
            p.id = this.stages[-1].id + "_" + this.childCount
        else
            p.id = id
            
        p.stages = new ArrayList<PipelineStage>(this.stages)

        if(pipelineChannel) {
            p.branch.properties[pipelineChannel.name] = childName
        }

        this.children << p
        ++this.childCount
        return p
    }

    /**
     * Search through stages in the history to find those that belong to the given channel.
     * Where stages belong to the channel, create synthetic output stages that carry their
     * outputs, filtered on the branch variable associated to the channel.
     * 
     * @param branchName
     * @param pipelineChannel
     * @return  List of stages created to prioritise the channel inputs over the rest of the 
     *          inputs that would otherwise be resolved.
     */
    @CompileStatic
    List<PipelineStage> createChannelPriorityStages(String branchName, PipelineChannel pipelineChannel) {
        List<PipelineStage> inChannel = this.stages.findAll { stage ->
            log.info "Checking stage $stage.stageName with branch $stage.context.branch.name for input to channel branch $branchName, properties: " + stage.context.branch.properties
            return stage.context.branch.belongsToChannel(pipelineChannel)
        }

        List<PipelineStage> channelStages = []
        for(PipelineStage s in inChannel) {
            // It belongs to the channel: therefore we must extract outputs with the
            // matching source branch to be prioritised
            List<PipelineFile> outputs = s.context.@output?.findAll { it.sourceBranch.properties[pipelineChannel.name] == branchName  }
            List<PipelineFile> nextInputs = s.context.nextInputs?.findAll { it.sourceBranch.properties[pipelineChannel.name] == branchName  }

            if(outputs || nextInputs) {
                Branch matchingBranch = outputs[0]?.sourceBranch?:nextInputs[0].sourceBranch

                PipelineContext mergedContext = new PipelineContext(null, this.stages, s.context.pipelineJoiners, matchingBranch)
                if(outputs)
                    mergedContext.setRawOutput(outputs)
                if(nextInputs)
                    mergedContext.setNextInputs(nextInputs)

                PipelineStage mergedStage = new PipelineStage(mergedContext, s.body)
                mergedStage.stageName = s.stageName
                channelStages.add(mergedStage)
            }
        }

        log.info "Adding ${channelStages.size()} matching stages from ${inChannel.size()} in-channel stages due to fork into channel $pipelineChannel"
        return channelStages
    }
    
    @CompileStatic
    void initBranch(final String childName, final boolean nameApplied) {
        assert !childName.is(null)
        this.branch.@name = childName
        this.nameApplied = nameApplied
    }
    
    private void loadExternalStages() {
        GroovyShell shell = new GroovyShell(Runner.class.classLoader.rootLoader, externalBinding)
        def pipeFolders = [new File(System.properties["user.home"], "bpipes")]
        if(System.getenv("BPIPE_LIB")) {
            pipeFolders = System.getenv("BPIPE_LIB").split(Utils.isWindows()?";":":").collect { new File(it) }
        }
        
        while(true) {
          pipeFolders.addAll(loadedPaths)
          loadedPaths = []
          loadExternalStagesFromPaths(shell, pipeFolders, true, true)
          pipeFolders.clear() 
          
          if(loadedPaths.isEmpty())
              break
        }
    }
    
    static Set<String> allLoadedPaths = new HashSet()
    
    static List<File> currentLoadingPaths = Collections.synchronizedList([])
    
    private static void loadExternalStagesFromPaths(GroovyShell shell, List<File> paths, cache=true, includesLibs=false) {
        
        for(File pipeFolder in paths) {
            
            List<File> libPaths = []
            if(!pipeFolder.exists()) {
                log.warning("Pipeline folder $pipeFolder could not be found")
            }
            else
            if(pipeFolder.isFile()) {
                libPaths += [pipeFolder]
            }
            else
            if(pipeFolder.isDirectory()) {
                libPaths = pipeFolder.listFiles().grep { it.name.endsWith(".groovy") }
            }
            else {
                log.warning("Pipeline folder $pipeFolder was not a normal directory or file")
                System.err.println("Pipeline folder $pipeFolder was not a normal directory or file")
            }
            
            // Avoid recursive loading; caused by segments defined inside loaded files,
            // which attempt to reload everything inside the loadedPaths list
            libPaths = libPaths.grep { f -> !currentLoadingPaths.any { it.absolutePath == f.absolutePath } }
            
            libPaths.sort()
            
            currentLoadingPaths.addAll(libPaths)
            
            try {
                loadExternalStagesFromPathList(shell, libPaths, cache, includesLibs)
            }
            finally {
                currentLoadingPaths.remove(pipeFolder)
            }
            
            log.info "Adding stages from evaluation of $paths"
            PipelineCategory.addStages(shell.context)
            log.info "Added stages from evaluation of $paths"

        }
    }
    
    private static void loadExternalStagesFromPathList(GroovyShell shell, List<File> libPaths, boolean cache, boolean includesLibs) {
        
            log.info "Evaluating paths: $libPaths"
                
            // Load all the scripts from this path / folder
            libPaths.each { File scriptFile ->
                if(cache && allLoadedPaths.contains(scriptFile.canonicalPath)) {
                    log.info "Skip loading $scriptFile.canonicalPath (already loaded)"
                    return
                }
                
                log.info("Evaluating library file $scriptFile")
                try {
                    String scriptClassName = scriptFile.name.replaceAll('.groovy$','_bpipe.groovy')
                    String scriptText = scriptFile.text
                    if(scriptText.startsWith('#!')) {
                       scriptText = scriptText.substring(scriptText.indexOf('\n')+1) 
                    }
                    
                    Script script = shell.evaluate(PIPELINE_IMPORTS+
                        (includesLibs?" binding.variables['BPIPE_NO_EXTERNAL_STAGES']=true;":"") +
                        "bpipe.Pipeline.scriptNames['$scriptFile']=this.class.name;" +
                         scriptText + "\nthis", scriptClassName)
                    
                    log.info "Successfully evaluated " + scriptFile
                    script.getMetaClass().getMethods().grep { CachedMethod m ->
                        (m.declaringClass.name.endsWith("_bpipe") && !["__\$swapInit","run","main"].contains(m.name)) 
                    }.each { CachedMethod m ->
                        shell.context.variables[m.name] = { Object[] args -> script.getMetaClass().invokeMethod(script,m.name,args) }
                    }
                    log.fine "Binding now has variables: " + shell.context.variables
                    
                    if(cache)
                        allLoadedPaths.add(scriptFile.canonicalPath)
                }
                catch(Exception ex) {
                    log.log(Level.SEVERE,"Failed to evaluate script $scriptFile: "+ ex, ex)
                    throw new PipelineError("Error evaluating script '$scriptFile': " + ex.getMessage())
                }
            }
    }
    
    /**
     * This method is invoked from code generated by the @Transform annotation
     * 
     * @param stageName     name of stage that is declared to be a transformation
     * @param ext           new extension for file name produced by stage
     */
    static void declareTransform(String stageName, String ext) {
        println "Transform Declared:  $stageName maps to $ext"
        PipelineCategory.wrappers[stageName] = { body, input ->
            PipelineCategory.transform(ext) {
                body(input)
            }
        }
    }
    
    static Closure declarePipelineStage(String stageName, Closure c) {
        // println "Pipeline stage declared $stageName"
        PipelineCategory.closureNames[c] = stageName
        if(c.properties.containsKey("binding")) {
            c.binding.variables[stageName] = c
        }
        return c
    }
    
    /**
     * Paths that have been added to the script using the <code>load</code>
     * Bpipe command.
     */
    static List<File> loadedPaths = []
    
    /**
     * Genomes that have been loaded
     */
    static Map<String,RegionSet> genomes = [:]
    
    static Map<String, Map<String,Integer>> genomeChromosomeSizes = [:]

    /**
     * Set while a script supplied via the -s / --source option is being loaded,
     * so that {@link #run} can ignore any run statement it contains. This allows
     * a complete pipeline script (stages plus <code>run { ... }</code>) to be used
     * as a source of stages, eg: <code>bpipe execute -s pipeline.groovy hello</code>
     */
    static boolean sourceLoadInProgress = false

    /**
     * Load a script supplied via the -s / --source option. Identical to
     * {@link #load(String, boolean)}, except that any run statement in the
     * script (or in scripts it loads) is ignored.
     */
    static synchronized GroovyShell loadSource(String path) {
        boolean wasLoadingSource = sourceLoadInProgress
        sourceLoadInProgress = true
        try {
            return load(path)
        }
        finally {
            sourceLoadInProgress = wasLoadingSource
        }
    }

    /**
     * Include pipeline stages from the specified path into the pipeline
     * @param path
     */
    static synchronized GroovyShell load(String path, boolean allowRuntime=true) {
           
        File f = new File(path)
        if(!Utils.fileExists(f)) {
            // Attempt to resolve the file relative to the main script location if
            // it cannot be resolved directly
            f = new File(Config.scriptDirectory, path)
        }
        
        if(!f.exists() && (path ==~ 'http(s){0,1}://.*$')) {
            new File(".bpipe/scripts").mkdirs()
            f = new File(".bpipe/scripts/" + Utils.urlToFileName(path, "groovy"))
            if(!f.exists())
                f.text = new URI(path).toURL().text
        }
        
        if(!f.exists()) 
            throw new PipelineError("A script, requested to be loaded from file '$path', could not be accessed.")
            
        GroovyShell shell
        if(currentRuntimePipeline.get() && allowRuntime) {
            Pipeline pipeline = currentRuntimePipeline.get()
            Binding binding = new Binding()
            binding.variables = Runner.binding.variables.clone()
            shell = new GroovyShell(Runner.class.classLoader.rootLoader, binding)
            
            // Note: do not cache - different branches may need to load the same file
            // which caching would prevent
            loadExternalStagesFromPaths(shell, [f], false) 
            shell.context.variables.each { name, value ->
                log.info "Loaded variable $name into branch $pipeline.branch.name"
                pipeline.branch[name] = value
            }
        }
        else  {
            shell = new GroovyShell(Runner.class.classLoader.rootLoader, Runner.binding)
            loadExternalStagesFromPaths(shell, [f])
        }

        loadedPaths << f
        loadedScriptFiles.add(f)
        return shell
    }

    /**
     * Every script file loaded via {@link #load(String, boolean)} during this
     * invocation, whether from a pipeline's top-level statements or from within
     * a stage. Unlike {@link #loadedPaths} this is never drained, so it remains
     * available to consumers such as the ctags generator in generate-dsl mode.
     */
    static Set<File> loadedScriptFiles = new HashSet()
    
    /**
     * Map of custom file types (extension => list of mappings)
     */
    static Map<String,List<String>> fileTypeMappings = Collections.synchronizedMap([:])

    static synchronized void filetype(Map<String,List<String>> mappings) {
        mappings.each { 
            log.info "Registered custom file type $it.key => $it.value"
            fileTypeMappings[it.key]=it.value 
        }
    }
    
    static synchronized void config(Closure cfgClosure) {
        ConfigObject newConfig = new ConfigSlurper().parse(new ClosureScript(closure:cfgClosure))
        Config.userConfig.merge(newConfig)
        
        // In case there were any limits set, update the concurrency 
        // But we do not want to override settings from command line or bpipe.config here
        Concurrency.instance.initFromConfig(false)
    }
    
    /**
     * These genomes are automatically converted from UCSC format if specified.
     * That is, we still download gene / genome definitions from UCSC in UCSC format,
     * but strip off the 'chr' from sequence names. No liftover is performed.
     */
    static Map CONVERTED_GENOMES = [
                                    'GRCh37' : 'hg19',
                                    'GRCh38': 'hg38'
                                   ] 
    
    static String defaultGenome = null
    
    static String defaultGenomeChrPrefix = 'chr'
    
    static synchronized void genome(String name) {
        genome(contigs:false, name)
    }
    
    /**
     * Load the specified genome model into memory, possibly downloading it from UCSC
     * if necessary
     */
    static synchronized void genome(Map options, String name) {
        File genomesDir = BpipeDB.getFile("genomes")
        if(!genomesDir.exists())
            if(!genomesDir.mkdirs())
                throw new IOException("Unable to create directory to store genomes. Please check permissions for $genomesDir")
                
        // Construct a UCSC URL based on the given name and then download the genes from there
        File cachedGenome = new File(genomesDir, "${name}.ser.gz")
        File chromFile = new File(genomesDir,"chromInfo.${name}.txt")
        
        // Since we use UCSC as a data source we need to intelligently convert to a
        // corresponding UCSC genome identifier as well as record wither 'chr' is
        // prepended to chromosome symbols
        String ucscName = name
        boolean convertChromosomes = false
        if(name in CONVERTED_GENOMES) {
            ucscName = CONVERTED_GENOMES[name]
            convertChromosomes = true
            Pipeline.defaultGenomeChrPrefix = ''
        }
        else {
            Pipeline.defaultGenomeChrPrefix = 'chr'
        }
        
        try {
            Pipeline.genomes[name] = loadCachedGenome(cachedGenome, options.contig?true:false)
        }
        catch(Exception e) {
            
            log.info "Not able to load genome from cache file $cachedGenome($e): will attempt to download"
             
            if(cachedGenome.exists())
                cachedGenome.delete()
                
            String url = "http://hgdownload.soe.ucsc.edu/goldenPath/$ucscName/database/refGene.txt.gz"
            log.info "Downloading ensembl gene database from $url"
            println "MSG: Downloading genome from $url"
            openGenomeDownload(url).withStream { stream ->
                RegionSet genome = RegionSet.index(stream, convertChromosomes) 
                genome.name = name
                new FileOutputStream(cachedGenome).withStream { outStream ->
                    new ObjectOutputStream(outStream) << genome
                }
            }
                
            // Download chromosome sizes for specified genome
            url = "http://hgdownload.soe.ucsc.edu/goldenPath/$ucscName/database/chromInfo.txt.gz"
            log.info "Downloading chromosome sizes from $url"
            println "MSG: Downloading chromosome sizes from $url"
            new GZIPInputStream(openGenomeDownload(url)).withStream { stream ->
                chromFile.withOutputStream { outStream ->
                    outStream << stream
                }
            }
            Pipeline.genomes[name] = loadCachedGenome(cachedGenome, options.contig?true:false)
        }
        
       
        
        Pipeline.genomeChromosomeSizes[name] = 
            chromFile.readLines()*.tokenize('\t').collectEntries { [ convertChromosomes ? it[0].replaceAll('^chr','') :  it[0], it[1].toInteger() ]}
        
        Pipeline.defaultGenome = name
    }
    
    /**
     * Open a gzipped genome resource from UCSC, verifying that what comes back really
     * is gzip data.
     * <p>
     * A bare <code>new URL(url).openStream()</code> is not good enough here: HttpURLConnection
     * will not follow a redirect that changes protocol (http -> https), and it hands back the
     * body of 3xx responses and of any "friendly" block / rate-limit page served with a 200
     * as if it were the file. All of those then surface as an opaque
     * "Not in GZIP format" from GZIPInputStream, with no clue as to what the server actually
     * said. So redirects are followed explicitly (bounded), the status is checked, and the
     * first bytes are tested for the gzip magic number; on failure the error reports the
     * status, content type, final URL and the start of the body.
     *
     * @return  a stream positioned at the start of the (still compressed) gzip data
     */
    static InputStream openGenomeDownload(String url) {
        String current = url
        for(int hop=0; hop<5; ++hop) {
            HttpURLConnection conn = (HttpURLConnection)new URL(current).openConnection()
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 30000
            conn.readTimeout = 120000
            // Default Java user agents are a common target for bot filtering
            conn.setRequestProperty('User-Agent', "Bpipe/${Runner.version ?: 'dev'} (+https://github.com/ssadedin/bpipe)")

            int status = conn.responseCode
            if(status in [301, 302, 303, 307, 308]) {
                String location = conn.getHeaderField('Location')
                conn.disconnect()
                if(!location)
                    throw new IOException("Download of $url failed: HTTP $status redirect from $current had no Location header")
                current = new URL(new URL(current), location).toString()
                log.info "Genome download redirected ($status) to $current"
                continue
            }

            InputStream body = new BufferedInputStream(status >= 400 ? (conn.errorStream ?: new ByteArrayInputStream(new byte[0])) : conn.inputStream)
            body.mark(512)
            byte [] head = new byte[512]
            int n = 0
            int r
            while(n < head.length && (r = body.read(head, n, head.length - n)) > 0)
                n += r

            boolean isGzip = n >= 2 && (head[0] & 0xff) == 0x1f && (head[1] & 0xff) == 0x8b
            if(status == 200 && isGzip) {
                body.reset()
                return body
            }

            body.close()
            String snippet = new String(head, 0, n, 'ISO-8859-1').replaceAll(/[^\x20-\x7e\n]/, '.').trim()
            if(snippet.size() > 300)
                snippet = snippet.substring(0, 300) + '...'
            throw new IOException(
                "Download of $url did not return gzip data " +
                "(HTTP $status, Content-Type: ${conn.contentType}, final URL: $current). " +
                "Start of response: " + (snippet ?: '<empty>'))
        }
        throw new IOException("Download of $url failed: too many redirects (last: $current)")
    }

    /**
     * Load a genome from the given file, which should be a serialized RegionSet object.
     * 
     * @param cachedGenome  The file to load from
     * @param loadContigs   If true, unassembled contigs will be included, otherwise only
     *                      major chromosomes will be loaded.
     * @return  A regionset containing the entire genome which can be referenced in the 
     *          pipeline
     */
    static RegionSet loadCachedGenome(File cachedGenome, boolean loadContigs) {
        log.info "Loading cached genome : $cachedGenome"
        long startTimeMs = System.currentTimeMillis()
        RegionSet genome = RegionSet.load(cachedGenome) 
        if(!loadContigs) {
            genome.removeMinorContigs()
        }
        println "Finished loading genome $cachedGenome in ${System.currentTimeMillis() - startTimeMs} ms"
        return genome
    }
    
    
    /**
     * This method creates documentation for a pipeline based on the 
     * pipeline stage names and any configured documentation that is added to them
     */
    def documentation() {
        
        if(!documentation.title)
            documentation.title = "Pipeline Report"

        def outFile = Config.config.defaultDocHtml
        
        // We build up a list of pipeline stages
        // so the seed for that is a list with one empty list
        
        new ReportGenerator().generateFromTemplate(this,"index.html", outFile)
    }
    
    /**
     * Generate a GDSL file for IDE support by introspecting the pipeline's
     * binding after construction (which evaluates all load() statements).
     * 
     * @param host              The host binding object
     * @param pipelineBuilder   The pipeline closure
     * @param outputFile        Optional output file path (defaults to "bpipe.gdsl")
     */
    void generateDSL(Object host, Closure pipelineBuilder, String outputFile = "bpipe.gdsl") {

        // Construct the pipeline - this evaluates all load() statements
        constructPipeline(pipelineBuilder)

        // Collect all pipeline stages (closures registered with names)
        Map<String, String> stageNames = [:]
        PipelineCategory.closureNames.each { Closure closure, String name ->
            stageNames[name] = 'groovy.lang.Closure'
        }

        // Internal variables that should not be exported
        Set<String> internalVars = [
            'args', 'BPIPE_NO_EXTERNAL_STAGES', 'this', 'bpipe',
            'Pipeline', 'PipelineCategory', 'Bpipe', 'Runner'
        ] as Set

        // Collect all variables from the binding
        Map<String, String> typedVariables = [:]
        pipelineBuilder.binding.variables.each { String k, Object v ->
            if(!k.startsWith('_') && !internalVars.contains(k)) {
                typedVariables[k] = GenerateDSLCommand.inferType(v)
            }
        }

        // Also include variables from the external binding
        this.externalBinding.variables.each { k, v ->
            String key = k.toString()
            if(!key.startsWith('_') && !internalVars.contains(key) && !typedVariables.containsKey(key)) {
                typedVariables[key] = GenerateDSLCommand.inferType(v)
            }
        }

        // Detect named channels and add their names as String variables
        // When a channel is named (e.g. channel(files).named('sample')), the name
        // becomes accessible as a variable inside pipeline stage closures
        Map<String, String> channelNames = [:]
        pipelineBuilder.binding.variables.each { String k, Object v ->
            if(v instanceof PipelineChannel && ((PipelineChannel)v).name) {
                String channelName = ((PipelineChannel)v).name
                if(!typedVariables.containsKey(channelName)) {
                    channelNames[channelName] = 'java.lang.String'
                    typedVariables[channelName] = 'java.lang.String'
                }
            }
        }

        // Generate the GDSL content (IntelliJ IDEA)
        String gdslContent = GenerateDSLCommand.generateGDSLContent(typedVariables, stageNames)

        // Write the GDSL file
        File gdslFile = new File(outputFile)
        gdslFile.text = gdslContent

        // Generate the DSLD content (Eclipse)
        String dsldOutputFile = outputFile.replaceAll(/\.gdsl$/, '.dsld')
        if(dsldOutputFile == outputFile) {
            dsldOutputFile = outputFile + '.dsld'
        }
        String dsldContent = GenerateDSLCommand.generateDSLDContent(typedVariables, stageNames)

        // Write the DSLD file
        File dsldFile = new File(dsldOutputFile)
        dsldFile.text = dsldContent

        // Generate the ctags support files for editors that don't understand
        // GDSL/DSLD descriptors (vim, emacs, etc). A stub source file provides
        // the anchor lines and the tags file points at them, both in Exuberant
        // Ctags format.
        String ctagsSourceOutputFile = outputFile.replaceAll(/\.gdsl$/, '.stub.groovy')
        if(ctagsSourceOutputFile == outputFile) {
            ctagsSourceOutputFile = outputFile + '.stub.groovy'
        }
        String tagsOutputFile = outputFile.replaceAll(/\.gdsl$/, '.tags')
        if(tagsOutputFile == outputFile) {
            tagsOutputFile = outputFile + '.tags'
        }

        // The tags file references the stub file; both live side by side, so the
        // stub's basename as seen from the tags file's directory is what editors need.
        //
        // Stages and variables the user defined are resolved to their real location
        // in the pipeline script (or a loaded library) so that tag navigation opens
        // the actual definition. Bpipe's own built-in methods etc. have no such
        // definition and remain anchored in the stub file.
        List<File> definitionFiles = []
        if(Config.config.script) {
            definitionFiles << new File(Config.config.script as String)
        }
        // Use the never-drained registry of scripts loaded via load(), since
        // Pipeline.loadedPaths is emptied by stage discovery before this runs.
        definitionFiles.addAll(Pipeline.loadedScriptFiles.findAll { it != null && it.exists() })

        Map<String,String> ctagsContent = GenerateDSLCommand.generateCtagsContent(
            typedVariables,
            stageNames,
            new File(ctagsSourceOutputFile).name,
            definitionFiles,
            new File(tagsOutputFile).parentFile)

        // Write the ctags stub source file
        File ctagsSourceFile = new File(ctagsSourceOutputFile)
        ctagsSourceFile.text = ctagsContent.stub

        // Write the ctags tags file
        File tagsFile = new File(tagsOutputFile)
        tagsFile.text = ctagsContent.tags

        println ""
        println "Generated IDE support files:"
        println "  IntelliJ IDEA:    ${gdslFile.absolutePath}"
        println "  Eclipse:          ${dsldFile.absolutePath}"
        println "  Ctags (vim/emacs): ${tagsFile.absolutePath}"
        println ""
        println "  ${stageNames.size()} pipeline stages"
        println "  ${typedVariables.size() - stageNames.size() - channelNames.size()} variables"
        if(channelNames) {
            println "  ${channelNames.size()} named channel(s): ${channelNames.keySet().join(', ')}"
        }
        println ""
        println "Place these files in your project root for IDE support."
        println "For ctags-based editors, point your tag search at ${tagsFile.name}"
        println "(the companion ${ctagsSourceFile.name} file provides the tag anchor lines)."
        println ""
    }

    def generateCustomReport(String reportName) {
        try {
            def outFile = reportName + ".html"
          documentation.title = "Report"
          new ReportGenerator().generateFromTemplate(this,reportName + ".html", outFile)
        }
        catch(PipelineError e) {
            System.err.println "\nA problem occurred generating your report:"
            System.err.println e.message + "\n"
        }
    }
    
    /**
     * Fills the given list with meta data about pipeline stages derived 
     * from the current pipeline's execution.  
     * 
     * @param pipelines
     */
    void fillDocStages(List pipelines) {
        
        log.fine "Filling stages $stages"
        
        for(List docStages in pipelines.clone()) {
            
            for(PipelineStage s in stages) {
                    
                // No documentation for anonymous joiner stages
                if(s.body in joiners)
                    continue
                    
                if(!s.children && s?.context?.stageName != null) {
                    log.info "adding stage $s.context.stageName from pipeline $this"
                    pipelines.each { it << s }
                }
                    
                if(s in docStages || (parent != null && s in parent.stages))
                    continue
                    
                // if it has children, generate them
                if(s.children) {
                
                    // Take out the original
                    pipelines.remove(docStages)
                    
                    // Replace it for an entry with each child pipeline
                    pipelines.addAll s.children.collect { Pipeline childPipeline ->
                        List childStages = [ [] ]
                        childPipeline.fillDocStages(childStages)
                        return childStages
                    }.collect { it[0] }
                }
            }
        }
        
        log.fine "Result: $pipelines"
    }
    
    /**
     * Generate a model of the pipeline in the form of Groovy Node objects
     * 
     * @param host
     * @param pipeline  Closure that is to execute the pipeline
     * @return  A tree of Nodes reflecting the pipeline structure
     */
    Map diagram(Object host, Closure pipeline) {
        
        try {
            Pipeline.builderCategory = DefinePipelineCategory
            
            // We have to manually add all the external variables to the outer pipeline stage
            this.externalBinding.variables.each {
                log.info "Loaded external reference: $it.key"
                if(!pipeline.binding.variables.containsKey(it.key))
                    pipeline.binding.variables.put(it.key,it.value)
                else
                    log.info "External reference $it.key is overridden by local reference"
            }
            
            // Figures out what the pipeline stages are 
            if(host)
                pipeline.setDelegate(host)
                
            DefinePipelineCategory.reset()
            use(DefinePipelineCategory) {
                def realizedPipeline = pipeline()
                Utils.box(realizedPipeline).each { realizedBranch ->
                    if(!(realizedBranch in PipelineCategory.closureNames) && (realizedBranch !=null)) {
                        if(realizedBranch instanceof Closure) {
                            realizedBranch()
                        }
                    }
                    else {
                        DefinePipelineCategory.inputStage.appendNode(
                            PipelineCategory.closureNames[realizedBranch])
                        
                        Node rootNode = DefinePipelineCategory.createNode(realizedBranch)
                        DefinePipelineCategory.edges.add(
                            new Edge(DefinePipelineCategory.inputStage, rootNode, RESOURCE))
                    }
                }
            }
            return [
                root : DefinePipelineCategory.inputStage, 
                nodes: DefinePipelineCategory.nodes, 
                edges: DefinePipelineCategory.edges*.toMap()
            ]
        }
        finally {
            Pipeline.builderCategory = PipelineCategory
        }
    }
    
    final int dumpTabWidth = 8
    
    void dump(Writer w, int indentLevel=0) {
        
        String indent = " " * (indentLevel+dumpTabWidth)
        w.println((" "*indentLevel) + this.node.name() + ":")
        this.node.children().each { Node n ->
            
            if(n.attributes().type == 'stage') {
                PipelineStage stage = n.attributes().stage
                if(!stage.synthetic)
                    w.println indent + stage.stageName
            }
            else
            if(n.attributes().type == 'pipeline') {
                n.attributes().pipeline.dump(w,indentLevel+dumpTabWidth)
            }
            else
            if(n.attributes().type == 'branchpoint') {
                w.println indent + "o------>"
                for(Node childPipelineNode in n.children()) {
                    def atts = childPipelineNode.attributes()
                    Pipeline p = atts.pipeline
                    p.dump(w,indentLevel+dumpTabWidth*2)
                }
            }
        }
    }
    
    /**
     * This method creates a diagram of the pipeline instead of running it
     */
    void renderMxGraph(Map structure, String fileName, boolean editor) {
               
        // Now make a graph
        // println "Found stages " + DefinePipelineCategory.stages
        if(editor) {
            new Graph(structure.root).display()
        }
        else {
            
            def opts = Runner.opts
            
            String outputExtension = opts.f ? "."+opts.f : ".png"
            String outputFileName = fileName+outputExtension

            log.info "Creating diagram $outputFileName"
            System.err.println "\nCreating diagram $outputFileName\n"

            if(opts.f == "json")  {
//                use(NodeListCategory) {
//                    new File(outputFileName).text = root.toJson()
//                }
                
                use(NodeListCategory) {
                    new File(outputFileName).text =    
                        JsonOutput.toJson(getNodeGraph(structure))
                }
            }
            else
            if(opts.f == "svg") 
                new Graph(structure.root).renderSVG(outputFileName)
            else
            if(opts.f == "png" || !opts.f) 
                new Graph(structure.root).renderPNG(outputFileName)
            else
                throw new PipelineError("Output format of ${opts.f} is not recognized / supported")
        } 
    }
    
    /**
     * Convert information from the Node representation of the pipeline into
     * a list of nodes and edges suitable for export as a graph structure.
     * 
     * @param Map   map containing a list of nodes under key 'nodes' and a list 
     *              of edges under entry 'edges'
     * @return
     */
    static Map getNodeGraph(Map structure) {
       [
            nodes: structure.nodes.collect { 
              [ 
                  name: it.value.name(),
                  id: it.value.attributes().id,
                  type: it.value.attributes().type
              ]
           },
           edges: structure.edges
      ] 
    }
    
    /**
     * Stores the given stage as part of the execution of this pipeline
     */
    void addStage(PipelineStage stage) {
        synchronized(this.stages) {
           
            stage.id = Pipeline.stageNodeIndex[stage.body]?.attribute('id')
            
            this.stages << stage
            this.myStages << stage
            
            node.appendNode(stage.stageName, [type:'stage','stage' : stage])
        }
    }
    
    /**
     * Stores a branching of the pipeline as a node on the pipeline structure
     * definition. 
     */
    Node addBranchPoint(String name) {
        this.node.appendNode(name, [type:'branchpoint'])
    }
    
    void summarizeOutputs(List stages) {
        
        Dependencies.instance.reset()
        
        // Flush any pending metadata writes before querying the graph
        // (critical for the SQLite async backend — ensures all data is persisted)
        Utils.time("Flush output metadata") {
            Dependencies.instance.store?.flush()
        }
        
        def graph = Dependencies.instance.outputGraph
        List<PipelineFile> leaves = Dependencies.instance.findLeaves(graph)*.values.flatten()*.outputFile
        
        List<String> all = formatOutputFiles(leaves)
        
        if(all.size() == 1) {
            log.info "Output is " + all[0]
            rootContext.msg "Output is " + all[0]
        }
        else
        if(all) {
            if(all.size() <= 5) {
                log.info "Outputs are: \n\t\t" +  all.join("\n\t\t")
                rootContext.msg "Outputs are: \n\t\t" +  all.join("\n\t\t")
            }
            else {
                rootContext.msg "Outputs are: \n\t\t" +  all[0..4].join("\n\t\t") + "\n\t\t... ${all.size()-5} more ..." 
            }
        }
        else {
            log.info "No tracked output files from this run"
        }
        rootContext.outputLog.flush()
    }

    @CompileStatic
    private List<String> formatOutputFiles(List<PipelineFile> all) {
        
        final Map<String, PipelineFile> runFiles = Dependencies.theInstance.outputFilesGenerated.collectEntries {
            [ it.toString(), it]
        }

        List<String> result = (List<String>)all
        
            // Sort to put files generated by this run first
            .sort { runFiles.containsKey(it?.toString()) ? 0 : 1 }
            
            // Remove files that don't exist any more
            .grep { PipelineFile pf -> pf && pf.exists() }
            
            .sort { -it.lastModified() }

            // Add 'pre-existing' for files that were not generated by this Bpipe run
            .collect {
                runFiles.containsKey(it.toString()) ? it : (it.toString() + ' (pre-existing)')
            }
            
        return result
    }
    
    /**
     * Convenience function to convert the given string to a file.
     * Also ensures that the file has a parent directory, which 
     * is useful so that the user can reliably refer to the folder
     * in which the file exists (otherwise, file.parentFile returns
     * null in certain cases, which can be unexpected).
     * 
     * @param fileName
     * @return
     */
    static File file(def fileName) {
        fileName = fileName.toString()
        File f = new File(fileName)
        if(!f.parentFile)
            f = new File(new File("."),fileName).canonicalFile
            
        if(!f.exists()) {
            new PipelineFile(f.path, StorageLayer.defaultStorage).flushMetadataAndCheckIfMissing(1000)
        }
        return f
    }
    
    List<String> cachedBranchPath = null
    
    @CompileStatic 
    List<String> getBranchPath() {
        
        if(cachedBranchPath != null)
            return cachedBranchPath
        
        Pipeline current = this
        List<String> branches = this.name ? (List<String>)[this.name] : (List<String>)[]
        while(current.parent != null && current.parent != current) {
            if(current.parent.name)
                branches.add(current.parent.name)
            current = current.parent
        }
        cachedBranchPath = branches
        return branches
    }
    
    /**
     * Compute a unique id for the current stage of this pipeline.
     * <p>
     * The id identifies the stage uniquely within the pipeline graph. Two separate
     * instances of the same stage within a pipeline will receive separate ids, while
     * two references at the same position in the graph (for example, executed in
     * parallel) will receive the same id.
     */
    String getStageId() {
        def result = stages.reverse().grep { PipelineStage stage ->
            stage instanceof FlattenedPipelineStage ||
                (!stage.synthetic && PipelineCategory.closureNames[stage.body])
        }.collect { PipelineStage stage ->
            if(stage instanceof FlattenedPipelineStage)
                stage.merged*.stageName.join(DefinePipelineCategory.stageSeparator)
            else
                stage.stageName 
        }.join(DefinePipelineCategory.stageSeparator)         
        
        println "Computed stage id: " + result
        
        return result
    }
    
    List<String> getUnappliedBranchNames() {
        if(nameApplied)
            return []
        Pipeline current = this
        List branches = this.name ? [this.name] : []
        while(current.parent != null && current.parent != current && !current.nameApplied) {
            if(current.parent.name)
                branches.add(current.parent.name)
            current = current.parent
        }
        return branches
    }
    
    /**
     * Define an optional variable, only if it was not already defined
     * 
     * @param variablesWithDefaults
     */
    static void var(Map variablesWithDefaults) {
        if(currentContext.get()) { // called from within pipeline stage
            currentContext.get().var(variablesWithDefaults)
        }
        else 
        for(Map.Entry e in variablesWithDefaults) {
            if(!Runner.binding.variables.containsKey(e.key)) {
                Runner.binding.variables[e.key] = e.value
            }
        }
    }
    
    /**
     * Explicitly fail the pipeline with the given message. Equivalent to 
     * <code>throw new PipelineError(message)</code>.
     * <p>
     * Inside a pipeline stage this is normally resolved to 
     * {@link PipelineContext#fail(String)}, which adds stage / branch context. This
     * static form (exposed to scripts via <code>import static Bpipe.*</code>) exists so that
     * <code>fail</code> also works at the top level of a script, eg: to validate
     * parameters before the pipeline starts running.
     */
    static void fail(String message) {
        PipelineContext ctx = currentContext.get()
        if(ctx != null) { // called from within pipeline stage
            ctx.fail(message)
        }
        throw new PipelineError(message)
    }
    
    /**
     * Because static imports take precedence over the closure delegate, having
     * {@link #fail(String)} here hides the {@link PipelineContext#fail(Sender)} form
     * inside stages (eg: <code>fail text { ... }</code>), so forward it explicitly.
     */
    static Sender fail(Sender s) {
        PipelineContext ctx = currentContext.get()
        if(ctx == null)
            throw new PipelineError("fail with a notification (eg: fail text { ... }) can only be used inside a pipeline stage")
        return ctx.fail(s)
    }
    
    static void options(Closure c) {
        
        String scriptName = new File(Config.config.script).name
        
        PrintStream oldErr = System.out
        ByteArrayOutputStream b = new ByteArrayOutputStream()
        System.out = new PrintStream(b)

        CliBuilder cli = new CliBuilder(
            usage:'bpipe run <bpipe options> ' + scriptName + ' <pipeline options> <input files>\n',
            width: Config.config.columns,

            // By default CliBuilder silently stops parsing at the first option it doesn't know, so
            // a mistyped option would cause all the options after it to be ignored and treated as
            // input files (or misreported as missing). Fail on the unknown option itself instead.
            stopAtNonOption: false)
        cli.with(c)
        
        OptionAccessor opts = cli.parse(Runner.binding.variables.args)
        System.out = oldErr
        if(!opts) {
            printStartMessage(new Date())
            System.err.println "\nERROR: One or more pipeline options were invalid or missing.\n"
            System.err.println(b.toString())
            Runner.normalShutdown = true
            System.exit(1)
        }
        
        Runner.binding.variables.args = opts.arguments() as List
        Runner.binding.variables.opts = opts
    }
}
