// Both run in containers, one through the local executor and one through a custom one
on_local = {
    produce("local.txt") {
    exec """
        echo "\$(cut -c 1-4 /etc/alpine-release)|\$API_TOKEN|\$SHARED|\$PLAIN|\$HOME" > $output.txt
    """, "local_command"
    }
}

on_cluster = {
    produce("cluster.txt") {
    exec """
        echo "\$(cut -c 1-4 /etc/alpine-release)|\$API_TOKEN|\$SHARED|\$PLAIN|\$HOME" > $output.txt
    """, "cluster_command"
    }
}

run {
    on_local + on_cluster
}
