# AUTHORIZED_KEY and SSH_PORT are set by run.sh

# Let ec2-user use the docker socket, as on an instance with docker installed
gid=$(stat -c %g /var/run/docker.sock)
group=$(getent group $gid | cut -d: -f1)
[ -n "$group" ] || { group=dockerhost; addgroup -g $gid $group; }
addgroup ec2-user $group

mkdir -p /home/ec2-user/.ssh /home/ec2-user/.aws
echo "$AUTHORIZED_KEY" > /home/ec2-user/.ssh/authorized_keys

# Stands in for the credentials of the instance profile
printf '[default]\naws_access_key_id = test\naws_secret_access_key = test\n' > /home/ec2-user/.aws/credentials
chown -R ec2-user:ec2-user /home/ec2-user
chmod 700 /home/ec2-user/.ssh
chmod 600 /home/ec2-user/.ssh/authorized_keys

ssh-keygen -A
exec /usr/sbin/sshd -D -e -p $SSH_PORT -o ListenAddress=127.0.0.1
