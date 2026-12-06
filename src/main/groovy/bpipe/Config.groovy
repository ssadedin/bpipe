package bpipe

import groovy.transform.CompileStatic
import groovy.util.ConfigObject;

import groovy.util.logging.Log;
import groovyx.gpars.GParsPool;

/**
 * Global configuration properties for Bpipe.
 * 
 * @author simon.sadedin@mcri.edu.au
 */
@Log
class Config {
    
    /**
     * Lower level configuration values.  These are not directly user 
     * exposed.
     */
    public static Map<String,Object> config = [
        
        // Environment to select, when multiple are availabe in a bpipe.config file
        environment: 'default',
        
        // Width of output to display
        columns: 100,
        
        // Default mode is "run", but "define" will just produce a definition
        // of the pipeline without executing it.
        mode : "run",
        
        // By default all outputs get created in the current directory, but
        // the user can override it from the command line and in the future
        // some features might make outputs go to separate directories
        // (eg: per sample, etc.)
        defaultOutputDirectory : ".",

        // Default name of doc pipeline html file
        defaultDocHtml: "index.html",

        // The maximum number of threads that Bpipe will launch 
        // when running jobs
        maxThreads : 32,
        
        // Whether the user set the threads or not by command line / config
        customThreads : false,
        
        // Whether to enable detection of changes to commands so
        // that outputs produced by them can be invalidated
        // This feature is still experimental, so off by 
        // default for now
        enableCommandTracking : false, 
        
        // For many commands we don't want the log files to persist
        // eg: the output of the help info
        // This flag is read on shutdown and if true, a 
        // marker file is written that causes the log files to be 
        // ignored / cleaned up 
        eraseLogsOnExit : true, 
        
        // If set to true an HTML report of the run is generated
        report: false, 
        
        // The PID of the Bpipe Java process (set immediately after startup)
        pid: null,
        
        // The path to the file that is capturing the output for this 
        // Bpipe run 
        outputLogPath: null,
        
        // Stages where the pipeline should break at (set with -u on command line)
        breakAt: [],
        
        // Stages where pipeline will enter dev mode
        devAt: [],
        
        // Whether a break has been triggered
        breakTriggered : false,
        
        // Branches to run: if empty all branches are run, can be set on command line to limit
        // to a particular branches
        branchFilter: [],

        // When true, all pipeline checks are skipped without execution
        skipChecks: false
    ]
    
    /**
     * Global region that may have been set for the pipeline (possibly using -L flag on command line)
     */
    static RegionValue region = null
        
    /**
     * Configured plugins
     */
    public static Map<String,BpipePlugin> plugins = [:]
    
    /**
     * A list of pipeline stages that should not be included in diagrams
     */
    static Set<String> noDiagram = new HashSet()
    
    /**
     * Configuration loaded from the local directory
     */
    public static Map<String,Object> userConfig

    /**
     * Paths to user-editable config files that were loaded during readUserConfig().
     * Used by dev mode to watch for config file changes and trigger reload.
     * Excludes the built-in config from $BPIPE_HOME since users don't edit that.
     */
    public static List<File> resolvedConfigFiles = []
    
    /**
     * Return an element from the user config (bpipe.config) that is expected to be a List
     * (multiple valued element), but which can be provided as an actual list or a comma separated string
     * 
     * @param name  the name of the config to query
     * @return      a List object containing the values. If the config is not specified, an empty list is returned.
     */
    @CompileStatic
    public static List<String> listValue(String name) {
        return listValue(Config.userConfig, name)
    }
    
    @CompileStatic
    static  <T> T  getOptionalUserConfigValue(List<String> path, T defaultValue) {

        Object cfg = userConfig
        
        for(String key in path) {

            if(!cfg.containsKey(key))
                return defaultValue

            if(cfg instanceof Map)
                cfg = ((Map)cfg)[key]
        }
        
        return cfg
    }

    /**
     * Safely interrogate a configuration for an attribute and interpret as a list
     * 
     * @return guaranteed non-null List
     */
    @CompileStatic
    public static List<String> listValue(Map cfg, String name) {
        if(cfg.is(null))
            return []
        Object rawValue = cfg.getOrDefault(name,[])
        if(rawValue.is(null))
            return []
        if(rawValue instanceof List)
            return (List)rawValue
        else
        if(rawValue instanceof CharSequence)
            return rawValue.toString().tokenize(',')*.trim()
        else
            throw new PipelineError("Configuration value ${name} is expected to be a string (text) value or a List object but was provided as type " + rawValue?.class?.name)
    }
    
    /**
     * Read user controlled configuration file from several cascading locations.
     * The different configuration files are read in order so that they take increasing
     * priority.
     * <li>.bpipeconfig in the user's home directory (lowest priority)
     * <li>bpipe.config in the location of the pipeline definition file
     * <li>bpipe.config in the location where the pipeline is running
     * 
     * (the last two above will often be the same, but when one pipeline for running many
     * different analyses it will be useful)
     */
    @CompileStatic
    public static void readUserConfig() {
        
        ConfigSlurper slurper = Config.config.environment == 'default' ? new ConfigSlurper() : new ConfigSlurper((String)Config.config.environment)

        Map binding = Runner.binding.getVariables().collectEntries {it}
        
        // Make the primary pipeline script location available to the config files
        binding.put('scriptPath', config.script)
        
        slurper.setBinding(binding)
        
        File builtInConfigFile = new File(System.getProperty("bpipe.home") +"/bpipe.config")
        
        // Allows running in-situ in project source distro root dir to work
        if(!builtInConfigFile.exists()) {
            builtInConfigFile = new File(System.getProperty("bpipe.home") + "/src/main/config", "bpipe.config")
        }
        
        Map<String,File> configFiles = [builtInConfig: builtInConfigFile]
        
        // The default way to prompt user for information is to ask at the console
        // Configuration in user home directory
        File homeConfigFile = new File(System.getProperty("user.home"), ".bpipeconfig")
        if(homeConfigFile.exists()) {
            configFiles.homeConfig = homeConfigFile
        }
        
        File configFile = new File("bpipe.config")
        
        // Configuration in directory next to main pipeline script
        if(config.script) {
            
            File bootstrapConfigFile = new File(new File((String)config.script).absoluteFile.parentFile, "bpipe.bootstrap.config")
            if(bootstrapConfigFile.exists()) {
                log.info "Reading bootstrap configuration from ${bootstrapConfigFile.absolutePath}"
                configFiles.bootstrapConfig = bootstrapConfigFile
            }

            File pipelineConfigFile = new File(new File((String)config.script).absoluteFile.parentFile, "bpipe.config")
            if(pipelineConfigFile.exists() && (pipelineConfigFile.absolutePath != configFile.absolutePath)) {
                log.info "Reading Bpipe configuration from ${pipelineConfigFile.absolutePath}"
                configFiles.pipelineConfig = pipelineConfigFile
            }
            else {
                log.info "No configuration file found in same dir as pipeline file ${pipelineConfigFile.absolutePath}"
            }
        }
        
//        builtInConfig.prompts.handler = { msg ->
//            print msg
//            return System.in.withReader { it.readLine() }
//        }
        
        
        // Configuration in local directory (where pipeline is running)
        if(configFile.exists()) {
            log.info "Reading Bpipe configuration from ${configFile.absolutePath}"
            configFiles.localConfig = configFile
        }
        else {
            log.info "No local configuration file found"
        }
        
        if(configFiles.bootstrapConfig) {
            ConfigObject cfg = slurper.parse(configFiles.bootstrapConfig.text)
            binding.put('configPath', configFiles.bootstrapConfig.canonicalPath)
            if(cfg.containsKey('libs')) {
                listValue(cfg,'libs').each {  lib ->
                    log.info "Adding $lib to Bpipe boostrap classpath"
                    slurper.classLoader.addURL(new File(lib).toURL())
                }
            }
            
            if(cfg.containsKey('parameters'))
                binding.putAll((Map)cfg.parameters)
        }
        
        Map<String,ConfigObject> configs = readParallelConfigs(slurper, configFiles)
       
        ConfigObject finalConfig = configs.builtInConfig ?: new ConfigObject()
        
       
        if(configs.homeConfig) {
            log.info "Merging home config file"
            finalConfig.merge(configs.homeConfig)
        }
        
        if(configs.bootstrapConfig) {
            log.info "Merging bootstrap config file"
            finalConfig.merge(configs.bootstrapConfig)
        }

        if(configs.pipelineConfig) {
            log.info "Merging pipeline config file"
            finalConfig.merge(configs.pipelineConfig)
        }
       
        if(configs.localConfig) {
            log.info "Merging local config file"
            finalConfig.merge(configs.localConfig)
        }
        
        if(!finalConfig.executor) {
            finalConfig.executor = "local"
        }
        else
            log.info "Default executor is $finalConfig.executor"
            
            
       // Allow user to over ride any value in config with local config 
       finalConfig.flatten().each { k,v ->
           
           if(k == "mode") 
               return
           
           if(config.containsKey(k)) {
               log.info "Overriding default config value ${config[k]} with user defined value ${v}"
               config[(String)k] = v
           }
       }
       
       userConfig = (Map<String,Object>)finalConfig

       if(userConfig.containsKey("noDiagram")) {
           def noDiagramStages = ((String)userConfig.noDiagram).split(",")
           log.info "The following stages are configured to be ignored in diagrams: $noDiagramStages"
           Config.noDiagram.addAll(noDiagramStages)
       }

       // Track user-editable config files for dev mode hot-reload (exclude built-in config)
       resolvedConfigFiles = configFiles.findAll { it.key != 'builtInConfig' && it.value.exists() }
                                        .collect { it.value }
       log.info "Resolved user config files for dev mode watching: $resolvedConfigFiles"
    }
    
    private static Map<String,ConfigObject> readParallelConfigs(final ConfigSlurper slurper, Map configFiles) {
        return GParsPool.withPool(configFiles.size()) {
            return configFiles.grep { ((Map.Entry<String,File>)it).value.exists() }
                              .collectParallel { Map.Entry<String,File> e ->
                                    File file = e.value
                                    def name = e.key
                                    Utils.time("Read config from $file") {
                                        [name, slurper.parse(file.toURI().toURL())]
                                    }
                              }
                              .collectEntries()
        }
    }
    
    /**
     * Reload all user config files and replace userConfig with the fresh merged result.
     * Used by dev mode when a config file modification is detected to pick up changes
     * without restarting the pipeline.
     */
    public static void reloadUserConfig() {
        log.info "Reloading user configuration files for dev mode"
        readUserConfig()
        // Secrets are defined in configuration, so pick up any changes to them
        bpipe.secrets.SecretManager.instance = null
        log.info "User configuration reloaded successfully"
    }

    public static void lockUserConfig() {
        userConfig = userConfig.collectEntries {  k, v ->
            if(v instanceof Map) {
                [k,v.asUnmodifiable()]
            }
            else {
                [k,v]
            }
        }
        userConfig = userConfig.asUnmodifiable()
    }
    
    /**
     * Return the directory in which the main pipeline script is situated
     */
    static File getScriptDirectory() {
        new File(config.script).canonicalFile.parentFile
    }
    
    static void initializePlugins() {
        // Check for plugins
        File pluginsDir = new File(System.properties["user.dir"]+"/.bpipe/plugins")
        if(!pluginsDir.exists()) {
            log.info "No plugins directory found: $pluginsDir"
            return
        }
        
        // For each subdirectory found, add and initialize the plugin
        pluginsDir.eachDir { File pluginDir ->
            Config.plugins[pluginDir.name] = new BpipePlugin(pluginDir.name, pluginDir)
        }
    }
}
