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
 * Redistributions in binary form must reproduce the above copyright notice,
 * this list of conditions and the following disclaimer in the documentation
 * and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
 * ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
 * (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
 * LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
 * ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package bpipe.cmd

import java.io.PrintStream
import java.io.PrintWriter
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.List

import bpipe.BpipeArchive
import groovy.util.logging.Log

/**
 * Display the history of Bpipe commands run in this directory.
 * Implemented in Java/Groovy rather than the launcher shell so that it can
 * transparently read history from an archived analysis.
 */
@Log
class HistoryCommand {

    List<String> args

    public HistoryCommand(List<String> args) {
        this.args = args
    }

    void run(PrintStream out) {
        PrintWriter writer = new PrintWriter(out, true)
        try {
            run(writer)
        }
        finally {
            writer.flush()
        }
    }

    void run(Writer out) {
        File history = BpipeArchive.resolve(".bpipe/history")
        if(!history.exists()) {
            out.println ""
            out.println "No history found"
            out.println ""
            return
        }

        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss")
        String dbPath = System.getenv("BPIPE_DB_DIR") ?:
            System.getProperty("user.home") + "/.bpipedb"

        history.eachLine { String cmdLine ->
            if(!cmdLine.trim())
                return

            String pid = cmdLine.contains('\t') ? cmdLine.substring(0, cmdLine.indexOf('\t')) : cmdLine
            String timestamp = ""

            List<File> candidates = [
                BpipeArchive.resolve(".bpipe/logs/${pid}.bpipe.log"),
                new File(dbPath, "jobs/${pid}"),
                BpipeArchive.resolve(".bpipe/history")
            ]

            for(File candidate in candidates) {
                if(candidate.exists()) {
                    timestamp = dateFormat.format(new Date(candidate.lastModified()))
                    break
                }
            }

            out.println "${timestamp}\t${cmdLine}"
        }
    }
}
