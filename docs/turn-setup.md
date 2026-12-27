# TURN server setup

coturn was set up on the droplet this way on 2026-12-27 (coturn 4.6.1). Logins over UDP, TCP and TLS, relaying between two logins, a refused wrong password and refused private peers were checked from another machine. Not checked yet: a real certificate renewal, and a call between two phones.

This adds coturn to the DigitalOcean droplet that already runs the live Relay backend behind Nginx. The droplet keeps serving the site the whole time. Each step says what it changes, and nothing here removes a firewall rule, a certificate, or the Nginx setup.

Replace these everywhere they appear:

- `REPLACE_ME_TURN_HOST`: the name the backend already uses on the droplet, without `https://` and without `/api/`. It is the `droplet` entry in `relayEnvs` in `mobile/app/build.gradle.kts`. Its certificate already exists, so no new DNS name or certificate is needed.
- `REPLACE_ME_DROPLET_PUBLIC_IP`: the droplet's public IPv4 address.

Run the server commands on the droplet with `sudo`. Never paste the secret into chat or commit it.

1. Look at the live server first. Change nothing yet.

   ```sh
   sudo ufw status verbose
   sudo ss -tulpn
   sudo ss -uln
   sudo certbot certificates
   ```

   Note which ports Nginx uses (80 and 443), whether ufw is active, and the certificate's name and path. If ufw is inactive, do not turn it on in this guide. Skip the ufw commands in step 7.

   Check the UDP list from `ss -uln` with care. coturn must allow the droplet's own public address as a peer, so anyone with a Relay account can reach, through the relay, every UDP service that listens on that address or on `0.0.0.0` or `[::]`. The firewall does not stop this. Services on `127.0.0.1` or `[::1]` only are not reachable, and the system's DHCP client (port 68) is normal. For anything else, find its program with `sudo ss -ulpn`. If you do not know what it is or what uses it, stop here and find out before installing coturn. If it does not need to be public, have it listen on `127.0.0.1` only, using its own settings, after checking that neither the site nor your own access depends on it.

2. Install coturn. This does not change Nginx.

   ```sh
   sudo apt update
   sudo NEEDRESTART_MODE=l apt install -y coturn
   ```

   `NEEDRESTART_MODE=l` makes the install only list the services that could be restarted, so it does not restart the live site's services.

   The package includes `turnutils_uclient`, used in step 10.

3. Keep the packaged config, then write ours. `cp -n` keeps an existing backup instead of overwriting it.

   ```sh
   sudo cp -n /etc/turnserver.conf /etc/turnserver.conf.packaged
   sudo cp deploy/coturn/turnserver.conf /etc/turnserver.conf
   sudo sed -i "s|REPLACE_ME_SECRET|$(openssl rand -hex 32)|" /etc/turnserver.conf
   sudo nano /etc/turnserver.conf
   sudo chown root:turnserver /etc/turnserver.conf
   sudo chmod 640 /etc/turnserver.conf
   ```

   Run the first two commands from the root of your clone of this repo. In `nano`, replace `REPLACE_ME_TURN_HOST` (in `realm` and the certificate paths) and `REPLACE_ME_DROPLET_PUBLIC_IP` (in `allowed-peer-ip`). The `sed` line writes the secret into the file. You will need the same value in step 9, so read it on the server with `sudo grep static-auth-secret /etc/turnserver.conf`, and keep it out of chat and git.

4. Turn the service on. Ubuntu ships coturn switched off.

   ```sh
   sudo sed -i 's/^#\?TURNSERVER_ENABLED=.*/TURNSERVER_ENABLED=1/' /etc/default/coturn
   grep TURNSERVER_ENABLED /etc/default/coturn
   ```

   Make it wait for the network. Otherwise, after a reboot, coturn can start before the droplet has its public address and not listen on it. Create `/etc/systemd/system/coturn.service.d/network-online.conf` (make the folder first with `sudo mkdir -p /etc/systemd/system/coturn.service.d`):

   ```ini
   [Unit]
   Wants=network-online.target
   After=network-online.target
   ```

   Then run `sudo systemctl daemon-reload`.

5. Put the certificate where coturn can read it. The live Let's Encrypt folder is not readable by the `turnserver` user, so copy it. Use the same name as step 1.

   ```sh
   sudo install -d -o root -g turnserver -m 750 /etc/coturn/certs/REPLACE_ME_TURN_HOST
   sudo install -o root -g turnserver -m 640 /etc/letsencrypt/live/REPLACE_ME_TURN_HOST/fullchain.pem /etc/coturn/certs/REPLACE_ME_TURN_HOST/fullchain.pem
   sudo install -o root -g turnserver -m 640 /etc/letsencrypt/live/REPLACE_ME_TURN_HOST/privkey.pem /etc/coturn/certs/REPLACE_ME_TURN_HOST/privkey.pem
   ```

   Alternative only if you want a separate name for TURN: add a DNS `A` record for it to the droplet's IP, wait until `dig +short NEW_NAME` shows the IP, then run `sudo certbot certonly --nginx -d NEW_NAME` and use that name in place of `REPLACE_ME_TURN_HOST` everywhere. Do not use `--standalone`, because port 80 belongs to Nginx.

6. Renew the copy with a deploy hook. certbot runs every deploy hook for every certificate that renews on this machine, so the hook must do nothing for other names. Create `/etc/letsencrypt/renewal-hooks/deploy/coturn.sh`:

   ```sh
   #!/bin/sh
   set -e
   [ "$RENEWED_LINEAGE" = "/etc/letsencrypt/live/REPLACE_ME_TURN_HOST" ] || exit 0
   DEST=/etc/coturn/certs/REPLACE_ME_TURN_HOST
   install -o root -g turnserver -m 640 "$RENEWED_LINEAGE/fullchain.pem" "$DEST/fullchain.pem"
   install -o root -g turnserver -m 640 "$RENEWED_LINEAGE/privkey.pem" "$DEST/privkey.pem"
   systemctl restart coturn
   ```

   Then make it executable with `sudo chmod 755 /etc/letsencrypt/renewal-hooks/deploy/coturn.sh`. The hook does not restart Nginx. Check that renewal still works with `sudo certbot renew --dry-run`. A dry run does not run the hook, so the copy is checked in the next real renewal.

7. Firewall: add the TURN ports only. Never delete a rule, and never change the rules for 80 or 443.

   If ufw is active (from step 1), add these and do not run `ufw enable`:

   ```sh
   sudo ufw allow 3478/udp
   sudo ufw allow 3478/tcp
   sudo ufw allow 5349/tcp
   sudo ufw allow 49152:49999/udp
   sudo ufw status verbose
   ```

   If ufw is inactive, skip these. The droplet then has no host firewall, so only the Cloud Firewall below matters.

   If the droplet has a DigitalOcean Cloud Firewall, add the same four inbound rules in Networking, then Firewalls. Leave the existing rules alone, including the ones for 80 and 443. A port open in ufw is still blocked by the Cloud Firewall.

8. Start coturn and check it, then check that the live site still answers.

   ```sh
   sudo systemctl enable coturn
   sudo systemctl restart coturn
   systemctl status coturn --no-pager
   sudo journalctl -u coturn -n 50 --no-pager
   sudo systemctl status nginx --no-pager
   ```

   The coturn log should show no errors about the certificate, the config file, or permissions.

9. Set the same name and secret on each backend that serves calls. Each backend reads them at start, so restart it afterwards. Setting only one of the two stops the backend at start with an error.

   Local backend, in PowerShell on this PC, before `runserver`:

   ```powershell
   $env:RELAY_TURN_HOST = "REPLACE_ME_TURN_HOST"
   $env:RELAY_TURN_SECRET = "the value from step 3"
   ```

   Render: in the web service's Environment settings, add both variables, then redeploy.

   The droplet's backend: add both variables to its own environment (for example its systemd unit's `Environment=` or env file), then restart it.

10. Test the server.

    a. Get a login. Sign in as a test account, using its phone number. `curl` asks for the password. The answer holds the `username` and `credential`, which last 12 to 18 hours. This example uses the local backend.

    ```sh
    curl -s -u REPLACE_ME_PHONE http://127.0.0.1:8000/api/calls/ice/
    ```

    b. Relay test with a valid login. Run it from another machine. Replace `USERNAME` and `CREDENTIAL` with the values from step a. Check the flags with `turnutils_uclient -h` for your version. Expect no lost packets.

    ```sh
    turnutils_uclient -u "USERNAME" -w "CREDENTIAL" -e REPLACE_ME_DROPLET_PUBLIC_IP -n 100 REPLACE_ME_TURN_HOST
    ```

    c. A wrong password is refused. Use the same command with `-w "wrong-password"`. Expect an unauthorized error and no relay.

    d. A peer on 127.0.0.1 is refused. Use the valid login with `-e 127.0.0.1`. Expect a forbidden peer error.
