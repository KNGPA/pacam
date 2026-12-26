# Protocole PACAM (version 1)

Le téléphone écoute en TCP sur le port **5757**. OBS se connecte au téléphone, par le câble ou par le réseau.

## Paquet

En-tête de 16 octets, grand-boutiste, puis les données :

| Octets | Champ |
|---|---|
| 0-1 | `PC` (0x50 0x43) |
| 2 | type |
| 3 | drapeaux (bit 0 : image clé) |
| 4-7 | taille des données (max 16 Mo) |
| 8-15 | horodatage en microsecondes (même horloge pour l'image et le son) |

## Types

| Type | Sens | Contenu |
|---|---|---|
| 1 HELLO | téléphone → OBS | JSON `{app:"PACAM", proto, name, platform, state}` ; `state` = `ok`, `waiting`, `busy`, `refused` |
| 2 FORMAT | téléphone → OBS | JSON `{codec:"h264"/"hevc", width, height, fps, rotation, audioRate, audioChannels}` |
| 3 VIDEO | téléphone → OBS | une image Annex B ; les images clés contiennent SPS/PPS(/VPS) |
| 4 AUDIO | téléphone → OBS | PCM 16 bits petit-boutiste entrelacé |
| 6 PONG | téléphone → OBS | vide |
| 16 HELLO | OBS → téléphone | JSON `{app:"PACAM", proto, id, source, name}` |
| 17 COMMAND | OBS → téléphone | JSON, tous les champs facultatifs : `height`, `fps`, `mbps`, `codec`, `torch` |
| 18 KEYFRAME | OBS → téléphone | vide, demande une image clé |
| 19 PING | OBS → téléphone | vide, une fois par seconde |

## Règles

- OBS parle en premier (16). Le téléphone répond HELLO, puis de nouveau HELLO quand `state` change.
- `id` identifie le PC. Par le réseau, le téléphone demande l'accord de l'utilisateur la première fois. Par le câble (connexion depuis 127.0.0.1), l'accord est automatique.
- Un seul client à la fois. Le même `source` remplace sa propre ancienne connexion ; un autre reçoit `busy`.
- Le téléphone coupe un client muet depuis 5 s ; OBS coupe un téléphone muet depuis 4 s.
- FORMAT précède toujours la première image et tout changement.
- `rotation` : degrés (0, 90, 180, 270) dans le sens horaire à appliquer pour que l'image soit droite.
- Le flux n'est pas chiffré : à utiliser sur un réseau de confiance.
