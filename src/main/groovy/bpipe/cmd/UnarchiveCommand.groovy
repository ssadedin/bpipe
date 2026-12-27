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

import java.io.Writer
import java.util.List

import bpipe.BpipeArchive
import groovy.util.logging.Log

/**
 * Restore the files of an archived analysis from its archive file.
 */
@Log
class UnarchiveCommand extends BpipeCommand {

    public UnarchiveCommand(List<String> args) {
        super("unarchive", args)
    }

    @Override
    public void run(Writer out) {
        parse('unarchive [--dir <dir>]') {
            dir 'Directory of Bpipe run to unarchive', longOpt:'dir', args:1, required: false, type: File
        }

        File dir = (opts.dir ?: new File('.')).canonicalFile
        File archive = BpipeArchive.archiveFile(dir)

        if(!archive.isFile())
            throw new IllegalArgumentException("No archive found at ${archive.path}")

        if(new File(dir, '.bpipe').exists())
            throw new IllegalArgumentException("Cannot unarchive: ${new File(dir, '.bpipe').path} already exists")

        BpipeArchive.extract(archive, dir)
        archive.delete()

        out.println "MSG: Restored files from ${archive.path}"
    }
}
