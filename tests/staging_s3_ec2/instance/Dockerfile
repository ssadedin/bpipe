# Stands in for an EC2 instance: reachable by ssh, with sudo, the aws tool and docker
FROM alpine:3.20
RUN apk add --no-cache bash openssh sudo rsync aws-cli docker-cli
RUN adduser -D -s /bin/bash ec2-user \
    && passwd -u ec2-user \
    && echo 'ec2-user ALL=(ALL) NOPASSWD: ALL' > /etc/sudoers.d/ec2-user \
    && touch /etc/bpipe-test-instance
COPY start.sh /start.sh
CMD ["bash", "/start.sh"]
