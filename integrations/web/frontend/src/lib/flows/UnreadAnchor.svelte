<script lang="ts">
  import { loop } from '../ui/motion';
</script>

<span class="session-signal" role="img" aria-label="Unread results">
  <span class="session-sprite anchor" use:loop={{ kind: 'buoy', active: true }}></span>
</span>
