# TURN server setup

Nothing in this file has been run yet.

This sets up coturn on the DigitalOcean droplet. It is the STUN and TURN server for calls, so no third party sees users' addresses.

Replace these everywhere they appear:

- `REPLACE_ME_TURN_HOST`: the name for the server, such as `turn` plus your domain. It must be on the certificate.
- `REPLACE_ME_DROPLET_PUBLIC_IP`: the droplet's public IPv4 address.

Run the server commands on the droplet, as a user with `sudo`. Never paste the secret into chat or commit it.

1. Point the name at the droplet. In your DNS, add an `A` record for `REPLACE_ME_TURN_HOST` with the droplet's public IP. Wait until `dig +short REPLACE_ME_TURN_HOST` prints that IP.

2. Install coturn and certbot. The coturn package also includes the test tool `turnutils_uclient`.

   ```sh
   sudo apt update
   sudo apt install -y coturn certbot
   ```

3. Copy the template and make the secret. Run this from the root of your clone of this repo.

   ```sh
   sudo cp deploy/coturn/turnserver.conf /etc/turnserver.conf
   sudo sed -i "s|REPLACE_ME_SECRET|$(openssl rand -hex 32)|" /etc/turnserver.conf
   sudo nano /etc/turnserver.conf
   sudo chown root:turnserver /etc/turnserver.conf
   sudo chmod 640 /etc/turnserver.conf
   ```

   In `nano`, replace `REPLACE_ME_TURN_HOST` (in `realm` and the certificate paths) and `REPLACE_ME_DROPLET_PUBLIC_IP` (in `allowed-peer-ip`) with the real values. The `sed` line before it makes the secret. Keep the secret out of chat and git. You will need the same value in step 10, so read it from the server only when you set the backend, with `sudo grep static-auth-secret /etc/turnserver.conf`.

4. Turn the service on. Ubuntu ships coturn switched off.

   ```sh
   sudo sed -i 's/^#\?TURNSERVER_ENABLED=.*/TURNSERVER_ENABLED=1/' /etc/default/coturn
   grep TURNSERVER_ENABLED /etc/default/coturn
   ```

5. Open the firewall. Allow SSH first, or you can lock yourself out. Port 80 is only for the certificate step, and you remove it in step 8.

   ```sh
   sudo ufw allow OpenSSH
   sudo ufw allow 80/tcp
   sudo ufw allow 3478/udp
   sudo ufw allow 3478/tcp
   sudo ufw allow 5349/tcp
   sudo ufw allow 49152:49999/udp
   sudo ufw enable
   sudo ufw status verbose
   ```

   If the droplet has a DigitalOcean Cloud Firewall, add the same inbound rules there (Networking, then Firewalls). A port open in ufw is still blocked by the Cloud Firewall.

6. Get a certificate from Let's Encrypt. Port 80 must be reachable from the internet.

   ```sh
   sudo certbot certonly --standalone -d REPLACE_ME_TURN_HOST
   ```

7. Copy the certificate where coturn can read it, and renew it the same way. The live folder is not readable by the `turnserver` user, so copy it. The hook runs after each renewal and restarts coturn.

   ```sh
   sudo install -d -o root -g turnserver -m 750 /etc/coturn/certs/REPLACE_ME_TURN_HOST
   sudo nano /etc/letsencrypt/renewal-hooks/deploy/coturn.sh
   sudo chmod 755 /etc/letsencrypt/renewal-hooks/deploy/coturn.sh
   sudo env RENEWED_LINEAGE=/etc/letsencrypt/live/REPLACE_ME_TURN_HOST /etc/letsencrypt/renewal-hooks/deploy/coturn.sh
   ```

   Put this in `coturn.sh`, with `REPLACE_ME_TURN_HOST` filled in:

   ```sh
   #!/bin/sh
   set -e
   DEST=/etc/coturn/certs/REPLACE_ME_TURN_HOST
   install -o root -g turnserver -m 640 "$RENEWED_LINEAGE/fullchain.pem" "$DEST/fullchain.pem"
   install -o root -g turnserver -m 640 "$RENEWED_LINEAGE/privkey.pem" "$DEST/privkey.pem"
   systemctl restart coturn
   ```

   Check renewals with `sudo certbot renew --dry-run`.

8. Close port 80 now that the certificate is issued.

   ```sh
   sudo ufw delete allow 80/tcp
   ```

9. Start coturn and check it.

   ```sh
   sudo systemctl enable --now coturn
   systemctl status coturn --no-pager
   sudo journalctl -u coturn -n 50 --no-pager
   ```

   The log should show no errors about the certificate, the config file, or permissions.

10. Set the same name and secret on each backend. The backend reads them when it starts, so restart it after you set them.

    Local backend, in PowerShell on this PC, before `runserver`:

    ```powershell
    $env:RELAY_TURN_HOST = "REPLACE_ME_TURN_HOST"
    $env:RELAY_TURN_SECRET = "the value from step 3"
    ```

    Render: in the web service's Environment settings, add `RELAY_TURN_HOST` and `RELAY_TURN_SECRET`, then redeploy.

    Setting only one of the two stops the backend at start with an error.

11. Test the server.

    a. Get a login. Sign in as a test account, using its phone number. `curl` asks for the password. The answer holds the `username` and `credential`, which last 12 hours.

    ```sh
    curl -s -u REPLACE_ME_PHONE http://127.0.0.1:8000/api/calls/ice/
    ```

    b. Relay test with a valid login. Run it from another machine. Replace `USERNAME` and `CREDENTIAL` with the values from step a. Check the flags with `turnutils_uclient -h` for your version. Expect no lost packets.

    ```sh
    turnutils_uclient -u "USERNAME" -w "CREDENTIAL" -e REPLACE_ME_DROPLET_PUBLIC_IP -n 100 REPLACE_ME_TURN_HOST
    ```

    c. A wrong password is refused. Use the same command with `-w "wrong-password"`. Expect an unauthorized error and no relay.

    d. A peer on 127.0.0.1 is refused. Use the valid login with `-e 127.0.0.1`. Expect a forbidden peer error.
